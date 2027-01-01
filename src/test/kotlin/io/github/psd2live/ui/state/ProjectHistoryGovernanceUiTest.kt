/** Verifies history compaction preferences, legacy migration prompts, and v3 solidification UI flows. */
package io.github.psd2live.ui.state

import io.github.psd2live.document.settings.HistoryCompactionSettings
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.testing.MESSAGE_BUNDLES
import io.github.psd2live.testing.awaitState
import io.github.psd2live.testing.messageBundle
import io.github.psd2live.testing.missingMessages
import io.github.psd2live.ui.components.compactionBannerMessage
import io.github.psd2live.ui.components.formatCompactionSize
import io.github.psd2live.ui.components.sanitizeCompactionSpinnerInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class ProjectHistoryGovernanceUiTest {

	@Test
	fun compactionPreferencesHaveExpectedDefaultsAndEvaluation() {
		val defaults = HistoryCompactionPreferences()
		assertTrue(defaults.historyCompactionEnabled)
		assertEquals(500, defaults.historyStepThreshold)
		assertEquals(200, defaults.historySizeThresholdMb)
		assertEquals(200, defaults.historyHotKeepSteps)
		assertEquals(30, defaults.historyReflogRetentionDays)
		assertFalse(defaults.persistFullHistoryOnSave, "Default save policy must be lightweight milestone mode (ADR Pillar 5.2)")
		assertFalse(HistoryCompactionSettings.Default.persistFullHistoryOnSave)

		assertNull(defaults.evaluate(nodeCount = 499, estimatedSizeBytes = 199L * HistoryCompactionPreferences.BYTES_PER_MB))

		val stepAlert = defaults.evaluate(nodeCount = 500, estimatedSizeBytes = 10L * HistoryCompactionPreferences.BYTES_PER_MB)
		assertNotNull(stepAlert)
		assertTrue(stepAlert.exceedsSteps)
		assertFalse(stepAlert.exceedsSize)
		assertTrue(compactionBannerMessage(stepAlert).contains("500"))

		val sizeAlert = defaults.evaluate(nodeCount = 20, estimatedSizeBytes = 250L * HistoryCompactionPreferences.BYTES_PER_MB)
		assertNotNull(sizeAlert)
		assertFalse(sizeAlert.exceedsSteps)
		assertTrue(sizeAlert.exceedsSize)
		assertTrue(compactionBannerMessage(sizeAlert).contains("200 MB"))

		val bothAlert = defaults.evaluate(nodeCount = 800, estimatedSizeBytes = 300L * HistoryCompactionPreferences.BYTES_PER_MB)
		assertNotNull(bothAlert)
		assertTrue(bothAlert.exceedsSteps)
		assertTrue(bothAlert.exceedsSize)
		assertTrue(compactionBannerMessage(bothAlert).contains("800"))

		// Disabling reminders suppresses alert regardless of size/steps.
		assertNull(defaults.copy(historyCompactionEnabled = false).evaluate(nodeCount = 5000, estimatedSizeBytes = 1024L * HistoryCompactionPreferences.BYTES_PER_MB))

		// Setting individual threshold to 0 disables only that check.
		val stepsDisabled = defaults.copy(historyStepThreshold = 0)
		assertNull(stepsDisabled.evaluate(nodeCount = 5000, estimatedSizeBytes = 50L * HistoryCompactionPreferences.BYTES_PER_MB))
		assertNotNull(stepsDisabled.evaluate(nodeCount = 10, estimatedSizeBytes = 250L * HistoryCompactionPreferences.BYTES_PER_MB))
	}

	@Test
	fun compactionPreferencesNormalizeOutOfRangeValues() {
		val normalized = HistoryCompactionPreferences(
			historyCompactionEnabled = true,
			historyStepThreshold = -10,
			historySizeThresholdMb = -5,
			historyHotKeepSteps = 0,
			historyReflogRetentionDays = 99999,
		).normalized()
		assertEquals(0, normalized.historyStepThreshold)
		assertEquals(0, normalized.historySizeThresholdMb)
		assertEquals(HistoryCompactionPreferences.MIN_HOT_KEEP_STEPS, normalized.historyHotKeepSteps)
		assertEquals(HistoryCompactionPreferences.MAX_REFLOG_RETENTION_DAYS, normalized.historyReflogRetentionDays)
	}

	@Test
	fun legacyMigrationPromptFormatsBackupNameForV1AndV2() {
		val v1 = LegacyMigrationPromptState(Path.of("character.psd2live"), detectedVersion = 1)
		assertEquals("character.v1.psd2live", v1.backupFileName)

		val v2 = LegacyMigrationPromptState(Path.of("dir", "hero.PSD2LIVE"), detectedVersion = 2)
		assertEquals("hero.v2.psd2live", v2.backupFileName)
	}

	@Test
	fun legacyManifestDetectorIdentifiesV1V2AndSkipsV3() {
		val dir = Files.createTempDirectory("psd2live-legacy-detect-")
		try {
			fun writeZip(name: String, manifest: String): Path {
				val path = dir.resolve(name)
				ZipOutputStream(Files.newOutputStream(path)).use { zip ->
					zip.putNextEntry(ZipEntry("manifest.json"))
					zip.write(manifest.toByteArray(Charsets.UTF_8))
					zip.closeEntry()
				}
				return path
			}

			val v1 = writeZip("old1.psd2live", """{"format":"PSD2Live","version":1}""")
			val v2 = writeZip("old2.psd2live", """{"format":"PSD2Live","version":2,"projectId":"p1"}""")
			val v3 = writeZip("new3.psd2live", """{"format":"PSD2Live","containerVersion":3,"minReaderVersion":3}""")
			val v3Retired = writeZip(
				"retired3.psd2live",
				"""{"format":"PSD2Live","containerVersion":3,"minReaderVersion":3,"projectId":"p2","schemaRegistry":{"materials":1,"rig.journal":1,"rig.warps":1,"rig.keyforms":1,"rig.meshSeeds":1}}""",
			)
			val v3Future = writeZip(
				"future3.psd2live",
				"""{"format":"PSD2Live","containerVersion":3,"minReaderVersion":3,"projectId":"p3","schemaRegistry":{"rig.futureSubtree":1}}""",
			)

			runBlocking {
				assertEquals(1, DefaultLegacyProjectMigrationBridge.detectLegacyVersion(v1))
				assertEquals(2, DefaultLegacyProjectMigrationBridge.detectLegacyVersion(v2))
				assertNull(DefaultLegacyProjectMigrationBridge.detectLegacyVersion(v3))
				assertEquals(3, DefaultLegacyProjectMigrationBridge.detectLegacyVersion(v3Retired))
				assertNull(DefaultLegacyProjectMigrationBridge.detectLegacyVersion(v3Future))
				assertNull(DefaultLegacyProjectMigrationBridge.detectLegacyVersion(dir.resolve("missing.psd2live")))
			}
		} finally {
			Files.walk(dir).use { paths ->
				paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
			}
		}
	}

	@Test
	fun projectHistorySettingsTopicAndAllNewI18nKeysArePresentInAllFourLanguages() {
		assertTrue(SettingsTopic.PROJECT_HISTORY in SettingsTopic.entries)
		assertEquals("settings.history.title", SettingsTopic.PROJECT_HISTORY.labelKey)

		val requiredKeys = listOf(
			"project.migration.title",
			"project.migration.subtitle",
			"project.migration.description",
			"project.migration.oldFileHandling",
			"project.migration.keepBackup",
			"project.migration.keepBackup.desc",
			"project.migration.cleanupOld",
			"project.migration.cleanupOld.desc",
			"project.migration.compatHint",
			"project.migration.openCompat",
			"project.migration.convertNow",
			"project.migration.converting",
			"project.migration.failed",
			"project.migration.doneWithBackup",
			"project.migration.doneCleaned",
			"project.migration.doneReadOnly",
			"project.migration.solidify.title",
			"project.migration.solidify.description",
			"project.migration.solidify.confirm",
			"project.migration.pathB.previewLoading",
			"project.migration.pathB.previewSummary",
			"project.migration.pathB.previewExact",
			"project.migration.pathB.previewChanges",
			"project.migration.pathB.previewDrift",
			"project.migration.pathB.previewDeferred",
			"settings.history.title",
			"settings.history.desc",
			"settings.history.group.thresholds",
			"settings.history.compactionEnabled",
			"settings.history.compactionEnabled.label",
			"settings.history.compactionEnabled.desc",
			"settings.history.stepThreshold",
			"settings.history.stepThreshold.desc",
			"settings.history.sizeThresholdMb",
			"settings.history.sizeThresholdMb.desc",
			"settings.history.group.retention",
			"settings.history.hotKeepSteps",
			"settings.history.hotKeepSteps.desc",
			"settings.history.reflogRetentionDays",
			"settings.history.reflogRetentionDays.desc",
			"settings.history.unit.steps",
			"settings.history.unit.days",
			"settings.history.group.current",
			"settings.history.currentStats",
			"settings.history.currentStats.value",
			"settings.history.currentStats.none",
			"settings.history.quickActions",
			"settings.history.quickActions.desc",
			"history.compaction.banner.steps",
			"history.compaction.banner.size",
			"history.compaction.banner.both",
			"history.compaction.banner.dismiss",
			"history.compaction.action.repack",
			"history.compaction.action.prune",
			"history.compaction.action.squash",
			"history.compaction.action.shallowSave",
			"history.compaction.action.settings",
			"history.compaction.done.repack",
			"history.compaction.done.prune",
			"history.compaction.done.squash",
			"history.compaction.done.shallowSave",
			"history.compaction.failed",
		)
		assertEquals(emptyList(), missingMessages(requiredKeys))
		for (bundle in MESSAGE_BUNDLES) {
			val props = messageBundle(bundle)
			for (key in requiredKeys) {
				assertTrue(!props.getProperty(key).isNullOrBlank(), "$bundle missing or blank key: $key")
			}
		}
	}

	@Test
	fun newUiComponentsRespectDccThemeAndModalRules() {
		val files = listOf(
			Path.of("src/main/kotlin/io/github/psd2live/ui/components/LegacyProjectMigrationDialog.kt"),
			Path.of("src/main/kotlin/io/github/psd2live/ui/components/SettingsProjectHistorySection.kt"),
			Path.of("src/main/kotlin/io/github/psd2live/ui/components/HistoryCompactionBanner.kt"),
		)
		val hardcodedColor = Regex("""Color\(\s*0x[0-9A-Fa-f]+""")
		for (file in files) {
			val text = file.readText()
			assertNull(hardcodedColor.find(text), "${file.fileName} must use LocalToolColors instead of hardcoded Color(0x...)")
			assertFalse(text.contains("●"), "${file.fileName} must not use decorative dots")
		}
		val dialogText = files[0].readText()
		assertTrue(dialogText.contains("ModalDialogFrame("), "LegacyProjectMigrationDialog must use ModalDialogFrame")
		assertTrue(dialogText.contains("onConfirm ="), "LegacyProjectMigrationDialog must support Enter via onConfirm")
		assertFalse(dialogText.contains("onConvertToV3"), "LegacyProjectMigrationDialog must drop obsolete onConvertToV3 callback")
		assertFalse(dialogText.contains("onOpenCompatibility"), "LegacyProjectMigrationDialog must drop obsolete onOpenCompatibility callback")
		val openCompatIdx = dialogText.indexOf("project.migration.openCompat")
		val convertNowIdx = dialogText.indexOf("project.migration.convertNow")
		assertTrue(openCompatIdx in 1 until convertNowIdx, "Primary action (Convert to v3 Now) must be last in footer")
	}

	@Test
	fun spinnerSanitizationAndDocumentSettingsConversionHandleEdgeValues() {
		assertNull(sanitizeCompactionSpinnerInt(Double.NaN, 0..1000))
		assertNull(sanitizeCompactionSpinnerInt(Double.POSITIVE_INFINITY, 0..1000))
		assertNull(sanitizeCompactionSpinnerInt(Double.NEGATIVE_INFINITY, 0..1000))
		assertEquals(0, sanitizeCompactionSpinnerInt(-50.0, 0..1000))
		assertEquals(1000, sanitizeCompactionSpinnerInt(1e12, 0..1000))
		assertEquals(42, sanitizeCompactionSpinnerInt(41.6, 0..1000))
		assertEquals("0 B", formatCompactionSize(-128L))

		// Out-of-range UI prefs must normalize cleanly instead of throwing in HistoryCompactionSettings.init.
		val raw = HistoryCompactionPreferences(
			historyCompactionEnabled = true,
			historyStepThreshold = -10,
			historySizeThresholdMb = 999_999,
			historyHotKeepSteps = 0,
			historyReflogRetentionDays = -1,
		)
		val doc = raw.toDocumentSettings()
		assertEquals(0, doc.historyStepThreshold)
		assertEquals(HistoryCompactionSettings.SIZE_THRESHOLD_MB_RANGE.last, doc.historySizeThresholdMb)
		assertEquals(HistoryCompactionSettings.HOT_KEEP_STEPS_RANGE.first, doc.historyHotKeepSteps)
		assertEquals(0, doc.historyReflogRetentionDays)
		assertEquals(HistoryCompactionSettings.HOT_KEEP_STEPS_RANGE.last, HistoryCompactionPreferences.MAX_HOT_KEEP_STEPS)
	}

	@Test
	fun viewModelCancelsInProgressLegacyMigrationAndReportsCompactionFailureCleanly() = runBlocking {
		val started = CompletableDeferred<Unit>()
		val cancelled = CompletableDeferred<Unit>()
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				vm.legacyMigrationBridge = object : LegacyProjectMigrationBridge {
					override suspend fun detectLegacyVersion(file: Path): Int = 2
					override suspend fun migrateToV3(
						file: Path,
						keepBackup: Boolean,
						onProgress: (Float) -> Unit,
					): LegacyMigrationActionResult {
						started.complete(Unit)
						try {
							delay(30_000L)
							return LegacyMigrationActionResult(file)
						} catch (e: kotlinx.coroutines.CancellationException) {
							cancelled.complete(Unit)
							throw e
						}
					}
				}

				val fakeLegacy = Path.of("demo-legacy.psd2live")
				vm.openProject(fakeLegacy)
				awaitState(
					description = "legacy migration prompt",
					timeoutMs = 5_000L,
					failureMessage = { vm.state.value.errorMessage },
				) { vm.state.value.legacyMigrationPrompt != null }
				assertEquals(2, vm.state.value.legacyMigrationPrompt?.detectedVersion)

				vm.convertAndOpenLegacyProject(keepBackup = true)
				withTimeout(5_000L) { started.await() }
				assertTrue(vm.state.value.legacyMigrationPrompt?.inProgress == true)

				// Explicit cancel mid-migration must abort the background job and clear the dialog.
				vm.dismissLegacyMigrationPrompt()
				withTimeout(5_000L) { cancelled.await() }
				assertNull(vm.state.value.legacyMigrationPrompt)

				// Compaction action errors must reset historyCompactionBusy and report to statusText.
				vm.historyCompactionBridge = object : HistoryCompactionActionBridge {
					override suspend fun repack(projectFile: Path?): HistoryCompactionActionResult =
						throw IllegalStateException("disk full")
					override suspend fun pruneUnusedBranches(): HistoryCompactionActionResult =
						HistoryCompactionActionResult(HistoryCompactionAction.PRUNE_BRANCHES, "")
					override suspend fun squashColdHistory(hotKeepSteps: Int): HistoryCompactionActionResult =
						HistoryCompactionActionResult(HistoryCompactionAction.SQUASH_COLD, "")
					override suspend fun saveShallowCopy(targetPath: Path): HistoryCompactionActionResult =
						HistoryCompactionActionResult(HistoryCompactionAction.SHALLOW_SAVE, "")
				}
				vm.triggerHistoryCompaction(HistoryCompactionAction.REPACK)
				awaitState(
					description = "compaction failure status",
					timeoutMs = 5_000L,
				) { !vm.state.value.historyCompactionBusy && vm.state.value.statusText.contains("disk full") }
				assertFalse(vm.state.value.historyCompactionBusy)
				assertTrue(vm.state.value.statusText.contains("disk full"))
			}
		}
	}

	@Test
	fun viewModelPromptsSolidificationAndRecomputePreviewForOpenedV3UnsolidifiedArchive() = runBlocking {
		val dir = Files.createTempDirectory("psd2live-v3-solidify-vm-")
		try {
			val project = SyntheticProject(dir.resolve("src"), layers = 1, size = 8, revisions = 1)
			val archive = dir.resolve("unsolidified-v3.psd2live")
			ProjectRepository(writeHeadCache = false).save(project.capture(), archive)

			withContext(Dispatchers.Main) {
				PSD2LiveViewModel().use { vm ->
					DesktopWorkspace(vm, dir.resolve("store-1")).use { workspace ->
						vm.attachWorkspace(workspace)
						vm.openProject(archive)
						awaitState(
							description = "v3 solidification prompt and recompute preview",
							timeoutMs = 15_000L,
							pollMs = 20L,
							failureMessage = { vm.state.value.errorMessage },
							diagnostics = { "gen=${vm.state.value.projectOpenGeneration}, prompt=${vm.state.value.legacyMigrationPrompt}" },
						) {
							vm.state.value.legacyMigrationPrompt != null &&
								vm.state.value.legacyMigrationPrompt?.recomputePreviewLoading != true
						}
						val prompt = assertNotNull(vm.state.value.legacyMigrationPrompt)
						assertEquals(3, prompt.detectedVersion)
						assertTrue(prompt.requiresSolidification)
						assertFalse(prompt.isLegacyContainer)
						val preview = assertNotNull(prompt.recomputePreview, "Path B recompute preview must be populated for opened v3 project")
						assertEquals(1, preview.affectedLayerIds.size)

						// Execute Path A (Lossless Solidify) with .bak.psd2live backup.
						vm.executeLegacyMigration(ProjectMigrationPath.LOSSLESS_SOLIDIFY, keepBackup = true)
						awaitState(
							description = "lossless solidification and backup save",
							timeoutMs = 15_000L,
							pollMs = 20L,
							failureMessage = {
								vm.state.value.errorMessage
									?: vm.state.value.projectSaveError
									?: vm.state.value.legacyMigrationPrompt?.errorMessage
							},
							diagnostics = {
								val s = vm.state.value
								"prompt=${s.legacyMigrationPrompt != null}, saving=${s.projectSaving}, dirty=${s.projectDirty}, meshes=${s.scene.meshes.size}, status=${s.statusText}"
							},
						) {
							val s = vm.state.value
							s.legacyMigrationPrompt == null &&
								!s.projectSaving &&
								!s.projectDirty &&
								s.scene.meshes.isNotEmpty() &&
								s.statusText.contains("unsolidified-v3.bak.psd2live")
						}
						assertTrue(vm.state.value.scene.meshes.isNotEmpty(), "Solidified v3 project must populate scene.meshes")
						assertNotNull(vm.state.value.rigEdits.landmarks, "Solidified v3 project must populate landmarks")
						assertTrue(Files.isRegularFile(dir.resolve("unsolidified-v3.bak.psd2live")))

						// Re-opening the solidified v3 archive in the same workspace must NOT trigger the solidification prompt again.
						val beforeGen = vm.state.value.projectOpenGeneration
						vm.openProject(archive)
						awaitState(
							description = "reopen solidified v3 archive",
							timeoutMs = 15_000L,
							pollMs = 20L,
							failureMessage = { vm.state.value.errorMessage },
						) {
							vm.state.value.projectOpenGeneration != beforeGen
						}
						assertNull(vm.state.value.legacyMigrationPrompt, "Already-solidified v3 project must not re-prompt")
					}
				}
			}
		} finally {
			Files.walk(dir).use { paths ->
				paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
			}
		}
	}

	@Test
	fun openExternalFileTriggersLegacyMigrationPromptInsteadOfBypassing() = runBlocking {
		val dir = Files.createTempDirectory("psd2live-ext-open-mig-")
		try {
			val fakeLegacy = dir.resolve("external-legacy.psd2live")
			Files.writeString(fakeLegacy, "stub")
			withContext(Dispatchers.Main) {
				PSD2LiveViewModel().use { vm ->
					vm.legacyMigrationBridge = object : LegacyProjectMigrationBridge {
						override suspend fun detectLegacyVersion(file: Path): Int = 3
						override suspend fun previewRecomputeArchive(file: Path) = null
						override suspend fun migrateToV3(
							file: Path,
							keepBackup: Boolean,
							onProgress: (Float) -> Unit,
						) = LegacyMigrationActionResult(file)
					}
					vm.openExternalFile(fakeLegacy.toString())
					awaitState(
						description = "legacy migration prompt via openExternalFile",
						timeoutMs = 5_000L,
						failureMessage = { vm.state.value.errorMessage },
					) { vm.state.value.legacyMigrationPrompt != null }
					val prompt = assertNotNull(vm.state.value.legacyMigrationPrompt)
					assertEquals(fakeLegacy.toAbsolutePath().normalize(), prompt.file)
					assertEquals(3, prompt.detectedVersion)
					assertTrue(prompt.requiresSolidification)
				}
			}
		} finally {
			Files.walk(dir).use { paths ->
				paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
			}
		}
	}
}
