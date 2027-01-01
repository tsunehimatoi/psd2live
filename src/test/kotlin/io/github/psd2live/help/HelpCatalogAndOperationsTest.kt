/**
 * Verifies multilingual MCP help pages, section extraction, search indexing,
 * strict schema validation for help operations, and CLI call syntax formatting.
 */
package io.github.psd2live.help

import io.github.psd2live.agent.AgentOperationDoc
import io.github.psd2live.agent.AgentOperationField
import io.github.psd2live.application.WorkspaceOperationContext
import io.github.psd2live.application.WorkspaceOperationRegistry
import io.github.psd2live.application.WorkspaceValidationException
import io.github.psd2live.application.helpErrorsMarkdown
import io.github.psd2live.application.helpGlossaryMarkdown
import io.github.psd2live.application.helpIndexMarkdown
import io.github.psd2live.application.helpWorkflowsMarkdown
import io.github.psd2live.application.registerHelpOperations
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.ui.components.cliCallSyntax
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HelpCatalogAndOperationsTest {
	@Test fun mcpDocPagesExistInAllLanguagesAndFixRenderModelName() {
		for (lang in AppLanguage.entries) {
			val workflows = helpWorkflowsMarkdown(lang)
			val glossary = helpGlossaryMarkdown(lang)
			val errors = helpErrorsMarkdown(lang)
			assertTrue(workflows.contains("view(op=render_model)"), "${lang.tag}: workflows should use view(op=render_model)")
			assertFalse(workflows.contains("view(op=render)"), "${lang.tag}: workflows must not reference view(op=render)")
			assertTrue(glossary.contains("history_node_id"), "${lang.tag}: glossary should define history_node_id")
			assertTrue(errors.contains("state_conflict"), "${lang.tag}: errors should document state_conflict")
		}
		val index = helpIndexMarkdown(AppLanguage.ENGLISH)
		assertTrue(index.contains(HelpCatalog.MCP_WORKFLOWS_PAGE))
		assertFalse(index.contains("`snapshot`"))
	}

	@Test fun sectionExtractionAndReverseOperationIndexWork() {
		val full = assertNotNull(HelpCatalog.pageMarkdown(HelpCatalog.MCP_WORKFLOWS_PAGE, AppLanguage.ENGLISH))
		assertTrue(full.startsWith("# PSD2Live MCP Workflow Recipes"))
		val section = assertNotNull(HelpCatalog.pageMarkdown(HelpCatalog.MCP_WORKFLOWS_PAGE, AppLanguage.ENGLISH, "Export to Targets"))
		assertTrue(section.contains("project(op=export_target)"))
		assertFalse(section.contains("Hot-Reload Loop"))
		assertNull(HelpCatalog.pageMarkdown(HelpCatalog.MCP_WORKFLOWS_PAGE, AppLanguage.ENGLISH, "nonexistent-section"))

		val pages = HelpCatalog.pagesForOperation("rig_generate")
		assertTrue("workflow" in pages)
		assertTrue(HelpCatalog.MCP_WORKFLOWS_PAGE in pages)
	}

	@Test fun searchIndexRanksAndFiltersAcrossManualTutorialsAndOperations() {
		val ops = listOf(
			HelpOperationEntry(
				id = "help_search",
				summary = "Search built-in help pages and operations.",
				description = "Search PSD2Live manual pages, tutorials, and registered operations by keyword.",
				kind = "query",
			),
			HelpOperationEntry(
				id = "rig_generate",
				summary = "Generate a full editable rig from a Layout project.",
				description = "Convert a Layout project to a full editable rig while preserving base meshes.",
				kind = "document",
			),
		)

		val opHits = HelpSearchIndex.search("help_search", kinds = setOf(HelpEntryKind.OPERATION), operations = ops)
		assertEquals("help_search", opHits.first().id)
		assertEquals(HelpEntryKind.OPERATION, opHits.first().kind)

		val manualHits = HelpSearchIndex.search("state_conflict", language = AppLanguage.ENGLISH, kinds = setOf(HelpEntryKind.MANUAL))
		assertTrue(HelpCatalog.MCP_ERRORS_PAGE in manualHits.map { it.id })

		val exactIdHits = HelpSearchIndex.search("mcp-errors", language = AppLanguage.ENGLISH, kinds = setOf(HelpEntryKind.MANUAL))
		assertEquals(HelpCatalog.MCP_ERRORS_PAGE, exactIdHits.first().id)

		val zhHits = HelpSearchIndex.search("修改器栈", language = AppLanguage.CHINESE, kinds = setOf(HelpEntryKind.MANUAL))
		assertTrue(zhHits.isNotEmpty())
		assertEquals("modifier-stack", zhHits.first().id)

		val tutorialHits = HelpSearchIndex.search("eye", language = AppLanguage.ENGLISH, kinds = setOf(HelpEntryKind.TUTORIAL))
		assertTrue(tutorialHits.isNotEmpty())
		assertTrue(tutorialHits.all { it.kind == HelpEntryKind.TUTORIAL })

		val closedExcluded = HelpSearchIndex.search("snapshot", language = AppLanguage.ENGLISH, kinds = setOf(HelpEntryKind.MANUAL), includeUnopened = false)
		assertTrue(closedExcluded.none { it.id == "snapshot" })
		val closedIncluded = HelpSearchIndex.search("snapshot", language = AppLanguage.ENGLISH, kinds = setOf(HelpEntryKind.MANUAL), includeUnopened = true)
		assertTrue(closedIncluded.any { it.id == "snapshot" })
	}

	@Test fun workspaceHelpOperationsValidateStrictSchemasAndReturnStructuredResults() = runBlocking {
		val registry = WorkspaceOperationRegistry()
		registerHelpOperations(registry)
		val ctx = WorkspaceOperationContext(MutationAuthor.AGENT)

		val searchOutput = registry.invoke(
			"help_search",
			buildJsonObject {
				put("query", "modifier_conversion_mismatch")
				put("kind", "manual")
				put("lang", "en")
				put("limit", 5)
			},
			ctx,
		)
		val items = searchOutput.data.getValue("items").jsonArray
		assertTrue(items.isNotEmpty())
		assertEquals(HelpCatalog.MCP_ERRORS_PAGE, items.first().jsonObject.getValue("id").jsonPrimitive.content)
		assertEquals(items.size, searchOutput.data.getValue("total").jsonPrimitive.int)

		val opSearchOutput = registry.invoke(
			"help_search",
			buildJsonObject {
				put("query", "help_get_page")
				put("kind", "operation")
			},
			ctx,
		)
		val opItems = opSearchOutput.data.getValue("items").jsonArray
		assertEquals("help_get_page", opItems.first().jsonObject.getValue("id").jsonPrimitive.content)

		val pageOutput = registry.invoke(
			"help_get_page",
			buildJsonObject {
				put("page_id", HelpCatalog.MCP_WORKFLOWS_PAGE)
				put("section", "Export")
				put("lang", "en")
			},
			ctx,
		)
		assertEquals(HelpCatalog.MCP_WORKFLOWS_PAGE, pageOutput.data.getValue("page_id").jsonPrimitive.content)
		assertTrue(pageOutput.data.getValue("markdown").jsonPrimitive.content.contains("export_target"))
		assertTrue(pageOutput.data.getValue("sections").jsonArray.size >= 5)
		assertTrue(pageOutput.data.getValue("operations").jsonArray.isNotEmpty())

		assertFailsWith<WorkspaceValidationException> {
			registry.invoke("help_search", buildJsonObject { put("query", "x"); put("unknown", true) }, ctx)
		}
		assertFailsWith<IllegalArgumentException> {
			registry.invoke("help_get_page", buildJsonObject { put("page_id", "does-not-exist") }, ctx)
		}
	}

	@Test fun cliCallSyntaxFormatsRequiredFlagsAndSkipsState() {
		val noRequired = AgentOperationDoc(
			id = "workspace_overview",
			description = "Overview",
			kind = "query",
			jobBacked = false,
			coreTool = "workspace_overview",
			coreOperation = null,
			fields = listOf(AgentOperationField("state", "string", required = true, description = "")),
		)
		assertEquals("p2l call workspace_overview", cliCallSyntax(noRequired))

		val withFlags = AgentOperationDoc(
			id = "help_get_page",
			description = "Get page",
			kind = "query",
			jobBacked = false,
			coreTool = "workspace_call",
			coreOperation = "help_get_page",
			fields = listOf(
				AgentOperationField("page_id", "string", required = true, description = ""),
				AgentOperationField("lang", "string", required = false, description = ""),
			),
		)
		assertEquals("p2l call help_get_page --page-id <page_id>", cliCallSyntax(withFlags))
	}
}
