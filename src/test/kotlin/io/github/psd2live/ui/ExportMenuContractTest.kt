/**
 * Verifies export menu target coverage, category structure, i18n keys, and dedicated model export modes.
 */
package io.github.psd2live.ui

import io.github.psd2live.application.ModelExportMode
import io.github.psd2live.application.WorkspaceCapture
import io.github.psd2live.application.WorkspaceExportSession
import io.github.psd2live.core.ExportService
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.project.rawConfig
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.missingMessages
import io.github.psd2live.ui.components.ExportMenuAction
import io.github.psd2live.ui.components.ExportMenuNode
import io.github.psd2live.ui.components.exportMenuNodes
import io.github.psd2live.ui.components.exportMenuTargetIds
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExportMenuContractTest {
	@Test fun exportMenuCoversEveryNonExperimentalTargetExactlyOnce() {
		val allTargets = ExportService.registry(PipelineConfig()).targets.map { it.id }
		val expected = allTargets.filterNot { it in ExportService.experimental }
		assertEquals(exportMenuTargetIds.size, exportMenuTargetIds.toSet().size, "Duplicate export targets in menu")
		assertEquals(expected.toSet(), exportMenuTargetIds.toSet(), "Menu targets must match non-experimental registry")
		assertTrue(exportMenuTargetIds.none { it in ExportService.experimental }, "Experimental targets must stay out of menu")
	}

	@Test fun exportMenuMatchesSixCategoryStructureAndHasAllI18nKeys() {
		val structure = exportMenuNodes.mapNotNull { node ->
			when (node) {
				is ExportMenuNode.Group -> node.id to node.items.map { it.id }
				is ExportMenuNode.Item -> node.leaf.id to listOf(node.leaf.id)
				ExportMenuNode.Separator -> null
			}
		}
		assertEquals(
			listOf(
				"runtime" to listOf("p2lrt", "moc3"),
				"cmo3" to listOf("cmo3"),
				"packaged" to listOf("vtube-studio", "web", "unity"),
				"image" to listOf("png-sequence", "sprite-sheet", "gif", "apng", "webp"),
				"video" to listOf("mp4", "webm", "mov"),
				"psd" to listOf("psd-pose", "sourcePsd"),
			),
			structure,
		)
		val labelKeys = buildList {
			add("menu.file.export")
			add("export.moc3.title")
			add("export.cmo3.title")
			add("export.can3")
			for (node in exportMenuNodes) when (node) {
				is ExportMenuNode.Group -> {
					add(node.labelKey)
					node.items.forEach { add(it.labelKey) }
				}
				is ExportMenuNode.Item -> add(node.leaf.labelKey)
				ExportMenuNode.Separator -> Unit
			}
		}
		assertEquals(emptyList(), missingMessages(labelKeys))
		val tutorialTargets = exportMenuNodes.flatMap { node ->
			when (node) {
				is ExportMenuNode.Group -> node.items
				is ExportMenuNode.Item -> listOf(node.leaf)
				ExportMenuNode.Separator -> emptyList()
			}
		}.filter { it.isTutorialExportTarget }
		assertEquals(listOf(ExportMenuAction.Moc3), tutorialTargets.map { it.action })
	}

	@Test fun dedicatedModelExportModesWriteOnlyRequestedFormat() = runBlocking {
		val document = Characters.head(physics = false)
		val baseConfig = document.rawConfig().copy(
			exportMoc3 = false,
			exportCmo3 = false,
			exportCan3 = false,
			exportJson = false,
			generateDeformers = false,
		)
		val pipeline = PSD2LivePipeline()
		val preview = pipeline.buildPreview(document.source, baseConfig)
		val capture = WorkspaceCapture(
			projectId = "test-export-modes",
			state = "s1",
			historyHead = "h1",
			revision = "r1",
			document = document,
			model = preview,
			auxiliary = JsonObject(emptyMap()),
			dirty = false,
			loadingIdentity = "test",
		)
		val session = WorkspaceExportSession(capture, "sample.psd", pipeline)
		val root = Files.createTempDirectory("export-menu-contract-")
		try {
			val mocDir = root.resolve("moc-only")
			val mocResult = session.model(mocDir, mode = ModelExportMode.MOC3_ONLY)
			val mocFiles = mocResult.getValue("files").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }
			assertTrue(mocFiles.any { it.endsWith(".moc3") }, "MOC3_ONLY must write .moc3: $mocFiles")
			assertFalse(mocFiles.any { it.endsWith(".cmo3") }, "MOC3_ONLY must not write .cmo3: $mocFiles")

			val cmoDir = root.resolve("cmo-only")
			val cmoResult = session.model(cmoDir, mode = ModelExportMode.CMO3_ONLY)
			val cmoFiles = cmoResult.getValue("files").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }
			assertTrue(cmoFiles.any { it.endsWith(".cmo3") }, "CMO3_ONLY must write .cmo3: $cmoFiles")
			assertFalse(cmoFiles.any { it.endsWith(".moc3") }, "CMO3_ONLY must not write .moc3: $cmoFiles")
		} finally {
			root.toFile().deleteRecursively()
		}
	}
}
