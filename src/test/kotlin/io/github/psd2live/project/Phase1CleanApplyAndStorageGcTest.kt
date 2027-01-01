/**
 * Verifies clean modifier apply-through, physical GC of unreachable plugins and historical rasters,
 * four-ledger storage accounting, and DCC theme/i18n compliance for the project storage panel.
 */
package io.github.psd2live.project

import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierPanelNode
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierDefinition
import io.github.psd2live.core.modifier.RigModifierEvaluator
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierRegistry
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.RigModifierJson
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.testing.MESSAGE_BUNDLES
import io.github.psd2live.testing.messageBundle
import io.github.psd2live.testing.missingMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.readText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Phase1CleanApplyAndStorageGcTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun applyThroughCleansGhostStateAndPhysicallyGcsEmbeddedPluginOnMilestoneSave() = runBlocking {
		val target = ModifierTarget("part", "body")
		val baseIr = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			parts = listOf(Part("body", "Body", emptyList(), drawOrder = 5)),
		)
		val pluginBytes = "phase1-clean-apply-plugin-binary".repeat(24).encodeToByteArray()
		val pluginSha = PackFileV3.sha256Hex(pluginBytes)
		val pluginRef = ModifierPluginReference("com.example.boost", "1.0.0", pluginSha)

		val boostDef = RigModifierDefinition(
			type = "custom.boost",
			version = 1,
			provides = setOf("boost"),
			composableKinds = setOf("part"),
			plugin = ModifierAlgorithmPlugin { rig, _, _ ->
				rig.copy(parts = rig.parts.map { if (it.id == "body") it.copy(drawOrder = it.drawOrder + 20) else it })
			},
		)
		val tailDef = RigModifierDefinition(
			type = "custom.tail",
			version = 1,
			composableKinds = setOf("part"),
			plugin = ModifierAlgorithmPlugin { rig, _, _ ->
				rig.copy(parts = rig.parts.map { if (it.id == "body") it.copy(drawOrder = it.drawOrder + 3) else it })
			},
		)
		val evaluator = RigModifierEvaluator(RigModifierRegistry(listOf(boostDef, tailDef)))

		val mDisabled = RigModifierInstance("m-disabled", "custom.tail", 1, listOf(target), enabled = false)
		val mBoostLocal = RigModifierInstance("m-boost", "custom.boost", 1, listOf(target))
		val mBoost = mBoostLocal.copy(plugin = pluginRef)
		val mKeep = RigModifierInstance("m-keep", "custom.tail", 1, listOf(target))

		// Freeze m-boost via applySelected and stamp its external plugin reference (same pattern as AppliedModifierNodeTest,
		// so evaluation & applyThrough do not depend on installing a synthetic plugin into global ModifierPluginStore.shared).
		val selectedWithGhost = evaluator.applySelected(
			baseIr,
			RigModifierStack(
				instances = listOf(mBoostLocal),
				initializationFailures = mapOf("m-boost" to "transient-before-apply-selected"),
				retryRevisions = mapOf("m-boost" to 9L),
			),
			"m-boost",
		)
		assertTrue(selectedWithGhost.initializationFailures.isEmpty(), "applySelected must clear initializationFailures for applied node")
		assertTrue(selectedWithGhost.retryRevisions.isEmpty(), "applySelected must clear retryRevisions for applied node")
		val frozenBoostNode = selectedWithGhost.appliedNodes.getValue("m-boost").let { node ->
			node.copy(capability = node.capability.copy(plugin = pluginRef))
		}
		val frozenBoostStack = RigModifierStack(
			instances = listOf(mBoost),
			appliedNodes = mapOf("m-boost" to frozenBoostNode),
		)

		val stackBefore = RigModifierStack(
			instances = listOf(mDisabled, mBoost, mKeep),
			appliedNodes = mapOf("m-boost" to frozenBoostNode),
			initializationFailures = mapOf("m-boost" to "recovered", "m-keep" to "keep-warn"),
			retryRevisions = mapOf("m-disabled" to 2L, "m-boost" to 4L, "m-keep" to 1L),
			organization = listOf(
				ModifierPanelNode(id = "folder/fx", name = "FX"),
				ModifierPanelNode(id = "m-disabled", parent = "folder/fx"),
				ModifierPanelNode(id = "m-boost", parent = "folder/fx"),
				ModifierPanelNode(id = "m-keep", parent = "folder/fx"),
			),
		)

		val expectedFullIr = evaluator.evaluate(baseIr, stackBefore).rig
		val appliedPrefix = evaluator.applyThrough(baseIr, stackBefore, "m-boost")
		val afterStack = appliedPrefix.stack

		// 1. Verify active stack clean exit & zero ghost metadata left behind for consumed modifiers
		assertEquals(listOf("m-keep"), afterStack.instances.map { it.id })
		assertTrue(afterStack.appliedNodes.isEmpty(), "Consumed appliedNodes must be cleared on applyThrough")
		assertEquals(setOf("m-keep"), afterStack.initializationFailures.keys)
		assertEquals(setOf("m-keep"), afterStack.retryRevisions.keys)
		assertEquals(
			listOf("folder/fx", "m-keep"),
			afterStack.organization.orEmpty().map { it.id },
			"Consumed modifier nodes must leave organization while keeping user folders and retained modifiers",
		)
		assertEquals(expectedFullIr, appliedPrefix.result.rig)

		// 2. Verify Clean Apply exit prunes unneeded appliedCapabilities (m-keep does not require m-boost's capability)
		// and requires zero runtime plugin packages.
		val afterStackJson = afterStack.toJson()
		assertTrue(
			afterStack.appliedCapabilities.isEmpty(),
			"Unneeded applied capability must be pruned when remaining modifiers do not require it",
		)
		assertTrue(
			RigModifierJson.pluginReferenceObjects(afterStackJson).isEmpty(),
			"No ghost plugin reference should remain in appliedCapabilities after pruning",
		)
		assertTrue(
			RigModifierJson.runtimePluginReferenceObjects(afterStackJson).isEmpty(),
			"Applied modifier must require zero runtime plugin packages",
		)

		// 3. Save initial archive with active unapplied plugin modifier -> embedded .p2lplugin is bundled
		val project = SyntheticProject(temp.resolve("clean-apply-proj"), layers = 2, size = 12, revisions = 1)
		val rootSel = project.tree.head()
		val docWithLivePlugin = rootSel.snapshot.copy(
			rigEdits = rootSel.snapshot.rigEdits.copy(
				modifierStack = RigModifierStack(instances = listOf(mBoost)).toJson(),
			),
		)
		val revLive = WorkspaceRevisions.of(docWithLivePlugin)
		val liveNode = project.tree.commit(rootSel.node.id, docWithLivePlugin, revLive, revLive, "Add boost plugin", "user").node

		val resolver = PluginPackageResolver { ref ->
			if (ProjectEmbeddedPlugins.extractReferenceSha256(ref) == pluginSha) {
				ResolvedPluginPackage("com.example.boost", "1.0.0", pluginSha, pluginBytes.size.toLong(), packageBytes = { pluginBytes })
			} else null
		}
		val archive = temp.resolve("clean-apply.psd2live")
		val repo = ProjectRepository(writeHeadCache = false, pluginPackageResolver = resolver)
		repo.save(project.capture(), archive)

		val pluginEntryPath = ProjectEmbeddedPlugins.entryPathForSha256(pluginSha)
		ZipFile(archive.toFile()).use { zip ->
			assertNotNull(zip.getEntry(pluginEntryPath), "Active plugin modifier must embed its .p2lplugin blob")
		}

		// 4. Open archive, Apply modifier at HEAD, and save using default lightweight milestone policy (persistFullHistory = false).
		// In-memory Session Undo keeps all 3 steps, while on-disk archive keeps root + HEAD and physically GCs .p2lplugin!
		repo.open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
			val fullyAppliedStack = evaluator.applyThrough(
				baseIr,
				frozenBoostStack,
				"m-boost",
			).stack
			assertTrue(fullyAppliedStack.instances.isEmpty())
			assertTrue(fullyAppliedStack.retiredIds.isEmpty(), "Full Apply must clear retiredIds")
			assertTrue(fullyAppliedStack.appliedCapabilities.isEmpty(), "Full Apply must clear appliedCapabilities")
			val docApplied = docWithLivePlugin.copy(
				rigEdits = docWithLivePlugin.rigEdits.copy(
					modifierStack = fullyAppliedStack.toJson(),
				),
			)
			val revApplied = WorkspaceRevisions.of(docApplied)
			opened.history.commit(liveNode.id, docApplied, revApplied, revApplied, "Apply boost modifier", "user")

			// Session Undo in memory still holds all 3 nodes (root -> live -> applied)
			assertEquals(3, opened.history.selections().size)

			val defaultCapture = ProjectSaveCapture(
				projectId = opened.projectId,
				history = opened.history.state(),
				presentation = opened.presentation,
				originalSource = opened.source,
				store = opened.store,
			)
			assertFalse(defaultCapture.persistFullHistory, "ProjectSaveCapture must default to lightweight milestone mode (ADR Pillar 5.2)")
			repo.save(defaultCapture, archive)
			// In-memory Session Undo remains untouched after milestone save
			assertEquals(3, opened.history.selections().size)
		}

		ZipFile(archive.toFile()).use { zip ->
			assertNull(zip.getEntry(pluginEntryPath), "Applied modifier's unreachable .p2lplugin must be physically GC'd on milestone save")
			assertNull(zip.getEntry(ProjectEmbeddedPlugins.PLUGINS_INDEX), "Empty plugins/index.json must be omitted")
		}
		val statsAfter = assertNotNull(ProjectFormatV3.inspectStats(archive))
		assertEquals(2, statsAfter.historyNodeCount, "Milestone save must persist only root + HEAD when no extra branches/tags exist")
		assertEquals(0, statsAfter.embeddedPluginCount)
		assertEquals(0L, statsAfter.embeddedPluginBytes)
	}

	@Test
	fun deletedHistoricalLayerRastersAreMeasuredInFourLedgersAndPhysicallyPurgedOnGcAndClearCache() = runBlocking {
		val project = SyntheticProject(temp.resolve("four-ledgers"), layers = 2, size = 16, revisions = 1)
		val rootSel = project.tree.head()

		// Step 1: Add a temporary painted layer with incompressible random pixels
		val rng = Random(4242)
		val tempPixels = ByteArray(16 * 16 * 4).also { bytes ->
			rng.nextBytes(bytes)
			for (i in 3 until bytes.size step 4) bytes[i] = 255.toByte()
		}
		val tempLayer = WorkspaceSourceLayer(
			id = LayerId("layer-ephemeral"),
			name = "Ephemeral Layer",
			groupPath = "",
			kind = SourceLayerKind.Raster,
			visible = true,
			order = 99,
			bounds = LayerBounds(0, 0, 16, 16),
			opacity = 1f,
			clipped = false,
			blend = LayerBlend.Normal,
			channelMask = ChannelMask.ALL,
			raster = LayerRaster(16, 16, tempPixels),
			sourceAssetId = null,
			sourceSpatialReferenceId = null,
			derived = false,
		)
		val docWithTempLayer = rootSel.snapshot.copy(
			source = WorkspaceSourceArt(16, 16, rootSel.snapshot.source.layers + tempLayer, emptyList()),
		)
		val revTemp = WorkspaceRevisions.of(docWithTempLayer)
		val tempNode = project.tree.commit(rootSel.node.id, docWithTempLayer, revTemp, revTemp, "Add ephemeral layer", "user").node

		// Step 2: Delete the temporary layer at HEAD and record a live modifier-head cache entry
		val docDeleted = docWithTempLayer.copy(
			source = WorkspaceSourceArt(16, 16, rootSel.snapshot.source.layers, emptyList()),
			rigEdits = docWithTempLayer.rigEdits.copy(modifierStack = RigModifierStack().toJson()),
		)
		val revDeleted = WorkspaceRevisions.of(docDeleted)
		val headNode = project.tree.commit(tempNode.id, docDeleted, revDeleted, revDeleted, "Remove ephemeral layer", "user").node

		val archive = temp.resolve("ledgers.psd2live")
		val repoWithCache = ProjectRepository(writeHeadCache = true)
		ProjectHeadCache.rememberModifierHead(revDeleted, "fp-wave1c") {
			"cached-modifier-head-payload".repeat(32).encodeToByteArray()
		}
		try {
			repoWithCache.save(
				ProjectSaveCapture(
					projectId = SyntheticProject.PROJECT,
					history = project.tree.state(),
					presentation = JsonObject(emptyMap()),
					originalSource = project.source,
					store = project.store,
					persistFullHistory = true,
				),
				archive,
			)
		} finally {
			ProjectHeadCache.clearModifierHeads()
		}

		// 1. Inspect Four Ledgers when full history + head cache are present
		val initialStats = assertNotNull(ProjectFormatV3.inspectStats(archive))
		assertEquals(3, initialStats.historyNodeCount)
		assertTrue(initialStats.headStateBytes > 0L, "HEAD ledger must be positive")
		assertTrue(initialStats.persistedHistoryBytes > 0L, "History ledger must be positive")
		assertEquals(1, initialStats.historicalRasterCount, "Deleted layer raster retained by commit 2 must be reported")
		assertTrue(initialStats.historicalRasterBytes > 0L, "Deleted layer raster byte size must be reported")
		assertTrue(initialStats.cacheBytes > 0L && initialStats.cacheEntryCount >= 1, "Acceleration cache ledger must be positive")

		// 2. Clear Acceleration Cache strips cache/* without losing history or HEAD state
		val afterCacheClear = ProjectFormatV3.clearCache(archive)
		assertEquals(0L, afterCacheClear.cacheBytes)
		assertEquals(0, afterCacheClear.cacheEntryCount)
		assertEquals(3, afterCacheClear.historyNodeCount)
		assertEquals(1, afterCacheClear.historicalRasterCount)
		ZipFile(archive.toFile()).use { zip ->
			assertTrue(zip.entries().toList().none { it.name.startsWith("${ProjectHeadCache.FOLDER}/") })
		}

		// 3. Purge intermediate history to milestones (root + HEAD) physically purges the deleted layer raster from assets/
		val sizeBeforeGc = Files.size(archive)
		val (afterGcStats, gcResult) = ProjectFormatV3.repackOrGc(
			archive,
			keepNodeIds = setOf(rootSel.node.id, headNode.id),
		)
		assertTrue(gcResult.removedObjects > 0, "GC must count removed Merkle & external raster objects")
		assertEquals(2, afterGcStats.historyNodeCount)
		assertEquals(0, afterGcStats.historicalRasterCount, "Deleted layer raster must be physically purged after milestone GC")
		assertEquals(0L, afterGcStats.historicalRasterBytes)
		assertTrue(Files.size(archive) < sizeBeforeGc, "Archive size must physically shrink after purging deleted raster")

		// Reopen and verify HEAD state is 100% intact
		repoWithCache.open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { reopened ->
			assertEquals(2, reopened.history.head().snapshot.source.layers.size)
			assertEquals(revDeleted, reopened.history.head().node.revisionId)
		}
	}

	@Test
	fun projectStoragePanelObeysDccThemeRulesAndSynchronizesFourLanguageCatalogs() {
		val panelFile = requireNotNull(io.github.psd2live.testing.SourceScanCache.resolveProductPath("ui/views/inspector/ProjectStoragePanelView.kt"))
		assertTrue(Files.isRegularFile(panelFile))
		val source = panelFile.readText()
		val hardcodedColor = Regex("""Color\(\s*0x[0-9A-Fa-f]+""")
		assertNull(hardcodedColor.find(source), "ProjectStoragePanelView must use LocalToolColors instead of Color(0x...)")
		assertFalse(source.contains("●"), "ProjectStoragePanelView must not use decorative dots")
		assertFalse(source.contains("Dialog("), "ProjectStoragePanelView must be a docked workspace module, not a modal dialog")

		val requiredKeys = listOf(
			"dock.storage",
			"storage.panel.title",
			"storage.panel.unsavedHint",
			"storage.action.refresh",
			"storage.summary.archiveTotal",
			"storage.summary.notSaved",
			"storage.summary.saveToInspect",
			"storage.summary.noProject",
			"storage.ledger.head",
			"storage.ledger.head.desc",
			"storage.ledger.plugins",
			"storage.ledger.plugins.desc",
			"storage.ledger.history",
			"storage.ledger.history.desc",
			"storage.ledger.deletedRasters",
			"storage.ledger.cache",
			"storage.ledger.cache.desc",
			"storage.policy.title",
			"storage.policy.sessionSteps",
			"storage.policy.persistFullHistory",
			"storage.policy.persistFullHistory.onDesc",
			"storage.policy.persistFullHistory.offDesc",
			"storage.actions.title",
			"storage.actions.desc",
			"storage.action.purgeMilestones",
			"storage.action.clearCache",
			"storage.action.saveCleanHead",
			"storage.action.done.purgeMilestones",
			"storage.action.done.clearCache",
		)
		assertEquals(emptyList(), missingMessages(requiredKeys))
		for (bundle in MESSAGE_BUNDLES) {
			val props = messageBundle(bundle)
			for (key in requiredKeys) {
				assertTrue(!props.getProperty(key).isNullOrBlank(), "$bundle missing or blank key: $key")
			}
		}
	}
}
