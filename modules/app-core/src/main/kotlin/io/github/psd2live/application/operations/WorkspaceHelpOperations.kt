/** Registers read-only help discovery operations and Markdown helpers backed by `HelpCatalog` and `HelpSearchIndex`. */
package io.github.psd2live.application

import io.github.psd2live.help.HelpCatalog
import io.github.psd2live.help.HelpEntryKind
import io.github.psd2live.help.HelpOperationEntry
import io.github.psd2live.help.HelpSearchIndex
import io.github.psd2live.i18n.AppLanguage
import kotlinx.serialization.json.*

/**
 * Registers read-only help discovery operations (`help_search`, `help_get_page`) backed by [HelpCatalog] and
 * [HelpSearchIndex], plus the registered operations in [registry].
 */
fun registerHelpOperations(registry: WorkspaceOperationRegistry) {
	val langEnum = AppLanguage.entries.map { it.tag }

	val searchRequestSchema = buildJsonObject {
		put("type", "object")
		put("additionalProperties", false)
		putJsonObject("properties") {
			putJsonObject("query") {
				put("type", "string")
				put("minLength", 1)
				put("description", "Keywords to search across manual pages, tutorials, and operation docs.")
			}
			putJsonObject("kind") {
				put("type", "string")
				putJsonArray("enum") { add("all"); add("manual"); add("tutorial"); add("operation") }
				put("description", "Filter results to manual pages, tutorials, operations, or all (default).")
			}
			putJsonObject("lang") {
				put("type", "string")
				putJsonArray("enum") { langEnum.forEach(::add) }
				put("description", "Language tag (en, zh, ja, ko). Defaults to en.")
			}
			putJsonObject("limit") {
				put("type", "integer")
				put("minimum", 1)
				put("maximum", 50)
				put("description", "Maximum number of ranked hits to return (1..50, default 10).")
			}
		}
		putJsonArray("required") { add("query") }
	}

	val getPageRequestSchema = buildJsonObject {
		put("type", "object")
		put("additionalProperties", false)
		putJsonObject("properties") {
			putJsonObject("page_id") {
				put("type", "string")
				put("minLength", 1)
				put("description", "Manual or tutorial page ID (e.g. mcp-workflows, mcp-glossary, mcp-errors, workflow).")
			}
			putJsonObject("section") {
				put("type", "string")
				put("minLength", 1)
				put("description", "Optional section heading filter to return only a matching ## or ### section.")
			}
			putJsonObject("lang") {
				put("type", "string")
				putJsonArray("enum") { langEnum.forEach(::add) }
				put("description", "Language tag (en, zh, ja, ko). Defaults to en.")
			}
		}
		putJsonArray("required") { add("page_id") }
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "help_search",
			description = "Search PSD2Live manual pages, tutorials, and registered MCP/workspace operations by keyword. Returns ranked hits with snippets, linked operations, and manual page IDs.",
			requestSchema = searchRequestSchema,
			kind = WorkspaceOperationKind.QUERY,
			resultSchema = WorkspaceHelpResultSchemas.search,
		),
	) { request, _ ->
		val query = request.getValue("query").jsonPrimitive.content
		val lang = AppLanguage.fromTag(request["lang"]?.jsonPrimitive?.contentOrNull) ?: AppLanguage.ENGLISH
		val kindFilter = request["kind"]?.jsonPrimitive?.contentOrNull?.takeUnless { it == "all" }
		val kinds = if (kindFilter == null) {
			HelpEntryKind.entries.toSet()
		} else {
			setOf(requireNotNull(HelpEntryKind.parse(kindFilter)) { "Unsupported help kind: $kindFilter" })
		}
		val limit = request["limit"]?.jsonPrimitive?.intOrNull ?: 10
		val operationEntries = if (HelpEntryKind.OPERATION in kinds) {
			registry.definitions().map { def ->
				HelpOperationEntry(
					id = def.id,
					summary = def.summary,
					description = def.description,
					kind = def.kind.name.lowercase(),
					jobBacked = def.jobBacked,
				)
			}
		} else {
			emptyList()
		}
		val hits = HelpSearchIndex.search(
			query = query,
			language = lang,
			kinds = kinds,
			operations = operationEntries,
			includeUnopened = false,
			limit = limit,
		)
		WorkspaceOperationOutput(
			buildJsonObject {
				put("query", query)
				put("lang", lang.tag)
				put("total", hits.size)
				putJsonArray("items") {
					hits.forEach { hit ->
						addJsonObject {
							put("id", hit.id)
							put("kind", hit.kind.key)
							put("title", hit.title)
							put("snippet", hit.snippet)
							put("score", hit.score)
							putJsonArray("operations") { hit.operations.forEach(::add) }
							putJsonArray("manual_pages") { hit.manualPages.forEach(::add) }
						}
					}
				}
			},
		)
	}

	registry.register(
		WorkspaceOperationDefinition(
			id = "help_get_page",
			description = "Read a built-in PSD2Live manual or tutorial page as Markdown (optionally narrowed to a single section heading), along with its available sections and linked MCP operations.",
			requestSchema = getPageRequestSchema,
			kind = WorkspaceOperationKind.QUERY,
			resultSchema = WorkspaceHelpResultSchemas.getPage,
		),
	) { request, _ ->
		val pageId = request.getValue("page_id").jsonPrimitive.content
		val section = request["section"]?.jsonPrimitive?.contentOrNull
		val lang = AppLanguage.fromTag(request["lang"]?.jsonPrimitive?.contentOrNull) ?: AppLanguage.ENGLISH
		val page = HelpCatalog.page(pageId)?.takeIf { it.opens }
			?: throw IllegalArgumentException("Unknown or unavailable help page: $pageId")
		val text = HelpCatalog.text(page.id, lang)
			?: throw IllegalArgumentException("Help page text not found: $pageId")
		val markdown = HelpCatalog.pageMarkdown(page.id, lang, section)
			?: throw IllegalArgumentException("Section not found in help page '$pageId': $section")
		val sections = HelpCatalog.sections(text.body).map { it.heading }
		val linkedOps = HelpCatalog.operations[page.id].orEmpty()
		WorkspaceOperationOutput(
			buildJsonObject {
				put("page_id", page.id)
				put("lang", lang.tag)
				put("root", page.root.key)
				put("status", page.status.name.lowercase())
				put("title", text.title)
				put("markdown", markdown)
				putJsonArray("sections") { sections.forEach(::add) }
				putJsonArray("operations") { linkedOps.forEach(::add) }
			},
		)
	}
}

object WorkspaceHelpResultSchemas {
	private val s = WorkspaceResultSchema
	private val lang = s.choices(*AppLanguage.entries.map { it.tag }.toTypedArray())
	private val hit = s.obj(
		mapOf(
			"id" to s.handle(),
			"kind" to s.choices(*HelpEntryKind.entries.map { it.key }.toTypedArray()),
			"title" to s.string(),
			"snippet" to s.string(),
			"score" to s.integer(0),
			"operations" to s.array(s.handle()),
			"manual_pages" to s.array(s.handle()),
		),
	)

	val search: JsonObject = s.obj(
		mapOf(
			"query" to s.string(),
			"lang" to lang,
			"total" to s.integer(0),
			"items" to s.array(hit),
		),
	)

	val getPage: JsonObject = s.obj(
		mapOf(
			"page_id" to s.handle(),
			"lang" to lang,
			"root" to s.choices(*HelpCatalog.Root.entries.map { it.key }.toTypedArray()),
			"status" to s.choices(*HelpCatalog.Status.entries.map { it.name.lowercase() }.toTypedArray()),
			"title" to s.string(),
			"markdown" to s.string(),
			"sections" to s.array(s.string()),
			"operations" to s.array(s.handle()),
		),
	)
}

/** Single-source-of-truth Markdown helpers for `AgentMcpService` resources (`psd2live://docs/{workflows,glossary,errors,index,page}`). */
fun helpWorkflowsMarkdown(language: AppLanguage = AppLanguage.ENGLISH): String =
	requireNotNull(HelpCatalog.pageMarkdown(HelpCatalog.MCP_WORKFLOWS_PAGE, language)) {
		"Missing built-in help page: ${HelpCatalog.MCP_WORKFLOWS_PAGE}"
	}

fun helpGlossaryMarkdown(language: AppLanguage = AppLanguage.ENGLISH): String =
	requireNotNull(HelpCatalog.pageMarkdown(HelpCatalog.MCP_GLOSSARY_PAGE, language)) {
		"Missing built-in help page: ${HelpCatalog.MCP_GLOSSARY_PAGE}"
	}

fun helpErrorsMarkdown(language: AppLanguage = AppLanguage.ENGLISH): String =
	requireNotNull(HelpCatalog.pageMarkdown(HelpCatalog.MCP_ERRORS_PAGE, language)) {
		"Missing built-in help page: ${HelpCatalog.MCP_ERRORS_PAGE}"
	}

fun helpIndexMarkdown(language: AppLanguage = AppLanguage.ENGLISH): String =
	HelpCatalog.indexMarkdown(language)

fun helpPageMarkdown(pageId: String, language: AppLanguage = AppLanguage.ENGLISH, section: String? = null): String? =
	HelpCatalog.pageMarkdown(pageId, language, section)
