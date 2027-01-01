/** Offline searchable CLI reference (`p2l help`) for domains, operations, and built-in guides. */
package io.github.psd2live

import io.github.psd2live.agent.AGENT_TOOL_FAMILIES
import io.github.psd2live.agent.AgentCapabilityScope
import io.github.psd2live.agent.AgentOperationDoc
import io.github.psd2live.agent.agentOperationDocs
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceOperationDefinition
import io.github.psd2live.application.WorkspaceOperationKind
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.help.HelpCatalog
import io.github.psd2live.help.HelpEntryKind
import io.github.psd2live.help.HelpOperationEntry
import io.github.psd2live.help.HelpSearchIndex
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.PrintStream
import java.nio.file.Files
import java.util.Locale

/**
 * `psd2live help [domains|<domain>|<operation_id>|search <keywords...>|guide <topic>|page <page_id>] [--scope ...] [--json]`
 *
 * Offline searchable documentation for CLI subcommands, MCP operations, and built-in manual pages.
 * Designed with a pluggable [HelpGuideSource] so `HelpCatalog` / `HelpSearchIndex` can be wired in directly.
 */
object HelpCli {
	const val OVERVIEW = """PSD2Live (p2l) CLI Reference

Subcommands:
  p2l server start|list|status|stop        Manage headless & GUI MCP server instances
  p2l call <operation> [flags]             Call any MCP operation from the shell (mcp2cli)
  p2l help [topic]                         Offline searchable reference for domains, ops & guides
  p2l mcp [flags]                          Run foreground headless Streamable HTTP MCP server
  p2l mcp stdio [flags]                    Native JVM stdio-to-Streamable-HTTP MCP bridge
  p2l export <file> --target <id>          Export .psd2live/.p2l or .psd to a target format
  p2l targets                              List available export targets and settings
  p2l animation ...                        Batch animation utilities
  p2l cubism ...                           Cubism SDK inspection utilities
  p2l ffmpeg ...                           FFmpeg download, install & PATH status utilities
  p2l --input <file.psd> [flags]           Legacy one-shot PSD conversion pipeline

Help Topics:
  p2l help domains                         List all operation domains
  p2l help <domain>                        List operations in a domain (e.g. `help view`, `help motion`)
  p2l help <operation_id>                  Full parameter table, CLI & MCP examples (e.g. `help workspace_inspect`)
  p2l help search <keywords...>            Search operations and built-in manual pages
  p2l help guide <topic>                   Read a built-in manual guide page (or `help guide list`)
  p2l help page <page_id>                  Read a built-in manual or tutorial page by ID

Quickstart Workflow:
  1. p2l server start --daemon --idle-timeout 600
  2. p2l call project_open --path /abs/path/character.psd2live
  3. p2l call workspace_overview
  4. p2l call view_render_model --scope canvas --out-dir ./captures
  5. p2l server stop

Global Options:
  --lang <en|zh-CN|ja|ko>                  Override output language
  --output <text|json>                     Select CLI output format (supported before or after subcommands)
  --scope <cubism|p2lrt|all>               Filter operations by capability scope (default: all)

Exit Codes:
  0  Success
  1  Operation / runtime failure (WorkspaceFailure)
  2  CLI argument / JSON / schema usage error
  3  Server unreachable, no matching instance, or authentication failure"""

	private val PRETTY_JSON = Json { prettyPrint = true }

	data class HelpGuidePage(
		val id: String,
		val title: String,
		val markdown: String,
		val operations: List<String> = emptyList(),
	)

	interface HelpGuideSource {
		fun listPages(lang: String): List<HelpGuidePage>
		fun findPage(idOrTopic: String, lang: String): HelpGuidePage?
		fun pagesForOperation(operationId: String): List<String>
	}

	data class HelpSnapshot(
		val definitions: List<WorkspaceOperationDefinition>,
		val docs: List<AgentOperationDoc>,
		val guides: HelpGuideSource,
	)

	data class Options(
		val mode: Mode = Mode.OVERVIEW,
		val topic: String? = null,
		val keywords: List<String> = emptyList(),
		val scope: String = "all",
		val json: Boolean = false,
	)

	enum class Mode { OVERVIEW, DOMAINS, TOPIC, SEARCH, GUIDE }

	fun parseOptions(arguments: List<String>, defaultJson: Boolean = false): Options {
		val rest = arguments.drop(1)
		val positional = ArrayList<String>()
		var scope = "all"
		var json = defaultJson
		var i = 0
		while (i < rest.size) {
			val arg = rest[i]
			when {
				arg == "--json" -> json = true
				arg == "--output" -> {
					if (i + 1 >= rest.size) throw CliUsageException("--output requires a value (text or json)")
					json = parseOutputFormatValue(rest[++i]) == "json"
				}
				arg.startsWith("--output=") -> {
					json = parseOutputFormatValue(arg.substringAfter('=')) == "json"
				}
				arg == "--scope" -> {
					if (i + 1 >= rest.size) throw CliUsageException("--scope requires a value")
					scope = HeadlessMcp.normalizeScope(rest[++i])
				}
				arg == "--help" || arg == "-h" -> return Options(mode = Mode.OVERVIEW, scope = scope, json = json)
				else -> {
					if (arg.startsWith("--")) throw CliUsageException("Unknown option for `help`: $arg")
					positional += arg
				}
			}
			i++
		}
		if (positional.isEmpty()) return Options(mode = Mode.OVERVIEW, scope = scope, json = json)
		return when (positional.first().lowercase(Locale.ROOT)) {
			"domains" -> Options(mode = Mode.DOMAINS, scope = scope, json = json)
			"search" -> {
				val kws = positional.drop(1)
				if (kws.isEmpty()) throw CliUsageException("Usage: p2l help search <keywords...> [--scope ...] [--output json]")
				Options(mode = Mode.SEARCH, keywords = kws, scope = scope, json = json)
			}
			"guide", "page" -> Options(
				mode = Mode.GUIDE,
				topic = positional.drop(1).joinToString(" ").trim().takeIf { it.isNotEmpty() },
				scope = scope,
				json = json,
			)
			else -> Options(mode = Mode.TOPIC, topic = positional.first(), scope = scope, json = json)
		}
	}

	@Volatile
	private var cachedOfflineSnapshot: HelpSnapshot? = null

	fun loadOfflineSnapshot(): HelpSnapshot {
		cachedOfflineSnapshot?.let { return it }
		val tempDir = Files.createTempDirectory("psd2live-help-catalog-")
		return try {
			val presentation = HeadlessPresentation()
			val host = WorkspaceHost(presentation, tempDir)
			val operations = WorkspaceOperations(host)
			try {
				val defs = operations.registry.definitions()
				val docs = agentOperationDocs(defs)
				HelpSnapshot(defs, docs, HelpCatalogGuideSource).also { cachedOfflineSnapshot = it }
			} finally {
				runQuietly { operations.close() }
				runQuietly { host.close() }
				runQuietly { presentation.close() }
			}
		} finally {
			runQuietly {
				Files.walk(tempDir).use { stream ->
					stream.sorted(Comparator.reverseOrder()).forEach { runQuietly { Files.deleteIfExists(it) } }
				}
			}
		}
	}

	fun run(
		arguments: List<String>,
		stdout: PrintStream = System.out,
		stderr: PrintStream = System.err,
		snapshotProvider: () -> HelpSnapshot = ::loadOfflineSnapshot,
		defaultJson: Boolean = false,
	): Int {
		val options = try {
			parseOptions(arguments, defaultJson = defaultJson)
		} catch (usage: CliUsageException) {
			stderr.println(usage.message)
			return CLI_EXIT_USAGE_ERROR
		} catch (e: IllegalArgumentException) {
			stderr.println(e.message)
			return CLI_EXIT_USAGE_ERROR
		}

		val lang = currentManualLang()

		return when (options.mode) {
			Mode.OVERVIEW -> {
				if (options.json) {
					stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
						put("subcommands", buildJsonArray {
							listOf("server", "call", "help", "mcp", "mcp stdio", "export", "targets", "animation", "cubism", "ffmpeg")
								.forEach { add(JsonPrimitive(it)) }
						})
						put("overview", OVERVIEW)
					}))
				} else {
					stdout.println(OVERVIEW)
				}
				CLI_EXIT_OK
			}
			Mode.DOMAINS -> renderDomains(snapshotProvider(), options, stdout)
			Mode.TOPIC -> renderTopic(snapshotProvider(), options, stdout, stderr)
			Mode.SEARCH -> renderSearch(snapshotProvider(), options, lang, stdout)
			Mode.GUIDE -> renderGuide(snapshotProvider(), options, lang, stdout, stderr)
		}
	}

	private fun renderDomains(snapshot: HelpSnapshot, options: Options, stdout: PrintStream): Int {
		val defs = snapshot.definitions.filter { matchesScope(it, options.scope) }
		val grouped = groupByDomain(defs)
		if (options.json) {
			stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
				put("scope", options.scope)
				put("domains", buildJsonArray {
					grouped.forEach { (domain, members) ->
						add(buildJsonObject {
							put("domain", domain)
							put("count", members.size)
							put("summary", domainSummary(domain))
							put("operations", buildJsonArray { members.forEach { add(JsonPrimitive(it.id)) } })
						})
					}
				})
			}))
			return CLI_EXIT_OK
		}
		stdout.println("Operation Domains (scope=${options.scope}, total=${defs.size}):")
		stdout.println()
		grouped.forEach { (domain, members) ->
			val summary = domainSummary(domain).take(84)
			stdout.println("  %-16s (%3d)  %s".format(domain, members.size, summary))
		}
		stdout.println()
		stdout.println("Run `p2l help <domain>` or `p2l help <operation_id>` for details.")
		return CLI_EXIT_OK
	}

	private fun renderTopic(snapshot: HelpSnapshot, options: Options, stdout: PrintStream, stderr: PrintStream): Int {
		val topic = options.topic!!.trim().lowercase(Locale.ROOT)
		val defs = snapshot.definitions.filter { matchesScope(it, options.scope) }
		val docsById = snapshot.docs.associateBy { it.id }

		// 1. Exact operation ID match
		val exactDef = snapshot.definitions.firstOrNull { it.id.equals(topic, ignoreCase = true) }
		if (exactDef != null) {
			val doc = docsById[exactDef.id]
			renderOperation(exactDef, doc, snapshot.guides.pagesForOperation(exactDef.id), options.json, stdout)
			return CLI_EXIT_OK
		}

		// 2. Domain match
		val grouped = groupByDomain(defs)
		val domainMembers = grouped[topic]
		if (domainMembers != null) {
			renderDomainDetail(topic, domainMembers, options, stdout)
			return CLI_EXIT_OK
		}

		// 3. Fallback: guide page match
		val guide = snapshot.guides.findPage(topic, currentManualLang())
		if (guide != null) {
			printGuidePage(guide, options.json, stdout)
			return CLI_EXIT_OK
		}

		stderr.println("Unknown help topic, domain, or operation: '$topic'. Try `p2l help search $topic` or `p2l help domains`.")
		return CLI_EXIT_USAGE_ERROR
	}

	private fun renderDomainDetail(
		domain: String,
		members: List<WorkspaceOperationDefinition>,
		options: Options,
		stdout: PrintStream,
	) {
		if (options.json) {
			stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
				put("domain", domain)
				put("scope", options.scope)
				put("summary", domainSummary(domain))
				put("operations", buildJsonArray {
					members.forEach { def ->
						add(buildJsonObject {
							put("id", def.id)
							put("summary", def.summary)
							put("kind", def.kind.name.lowercase(Locale.ROOT))
							put("capability", def.capability.key)
							def.abiVersion?.let { put("abi_version", it) }
							put("job_backed", def.jobBacked)
							put("batchable", def.batchable)
						})
					}
				})
			}))
			return
		}
		stdout.println("Domain: $domain (${members.size} operations, scope=${options.scope})")
		val summary = domainSummary(domain)
		if (summary.isNotBlank()) stdout.println(summary)
		stdout.println()
		members.forEach { def ->
			val capTag = def.abiVersion?.let { "[${def.capability.key} abi=$it]" } ?: "[${def.capability.key}]"
			val tags = buildList {
				add(capTag)
				if (def.jobBacked) add("[job]")
				if (def.batchable) add("[batch]")
				if (def.kind == WorkspaceOperationKind.QUERY) add("[read-only]")
			}.joinToString(" ")
			stdout.println("  %-32s %s".format(def.id, tags))
			stdout.println("    ${def.summary}")
		}
		stdout.println()
		stdout.println("Run `p2l help <operation_id>` for full parameter schema and examples.")
	}

	private fun renderOperation(
		def: WorkspaceOperationDefinition,
		doc: AgentOperationDoc?,
		manualPages: List<String>,
		asJson: Boolean,
		stdout: PrintStream,
	) {
		val capability = doc?.capability ?: def.capability.key
		val abiVersion = doc?.abiVersion ?: def.abiVersion
		val fields = doc?.fields.orEmpty()
		val cliExample = buildCliExample(def.id, fields)
		val mcpGroupedExample = buildMcpGroupedExample(def.id, doc)
		val mcpFlatExample = "${def.id}(request={...})"

		if (asJson) {
			stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
				put("id", def.id)
				put("summary", def.summary)
				put("description", def.description)
				put("kind", def.kind.name.lowercase(Locale.ROOT))
				put("capability", capability)
				abiVersion?.let { put("abi_version", it) }
				put("job_backed", def.jobBacked)
				put("batchable", def.batchable)
				put("read_only", def.kind == WorkspaceOperationKind.QUERY)
				put("destructive", def.destructive)
				put("fields", buildJsonArray {
					fields.forEach { f ->
						add(buildJsonObject {
							put("name", f.name)
							put("type", f.type)
							put("required", f.required)
							put("description", f.description)
						})
					}
				})
				putJsonObject("examples") {
					put("cli", cliExample)
					put("mcp_grouped", mcpGroupedExample)
					put("mcp_flat", mcpFlatExample)
				}
				put("manual_pages", buildJsonArray { manualPages.forEach { add(JsonPrimitive(it)) } })
			}))
			return
		}

		val capTag = abiVersion?.let { "[$capability abi=$it]" } ?: "[$capability]"
		val tags = buildList {
			add(capTag)
			add("[${def.kind.name.lowercase(Locale.ROOT)}]")
			if (def.jobBacked) add("[job]")
			if (def.batchable) add("[batch]")
			if (def.destructive) add("[destructive]")
		}.joinToString(" ")

		stdout.println("${def.id}  $tags")
		stdout.println()
		stdout.println(def.description)
		stdout.println()
		if (fields.isEmpty()) {
			stdout.println("Parameters: (none)")
		} else {
			stdout.println("Parameters:")
			fields.forEach { f ->
				val req = if (f.required) "required" else "optional"
				stdout.println("  --%-24s %-22s (%s)".format(f.name, f.type, req))
				if (f.description.isNotBlank()) stdout.println("      ${f.description}")
			}
		}
		stdout.println()
		stdout.println("Examples:")
		stdout.println("  CLI:          $cliExample")
		stdout.println("  MCP grouped:  $mcpGroupedExample")
		stdout.println("  MCP flat:     $mcpFlatExample")
		if (manualPages.isNotEmpty()) {
			stdout.println()
			stdout.println("Related manual pages: ${manualPages.joinToString(", ")}")
		}
	}

	private fun renderSearch(snapshot: HelpSnapshot, options: Options, lang: String, stdout: PrintStream): Int {
		val query = options.keywords.joinToString(" ").trim()
		val appLanguage = AppLanguage.fromTag(lang) ?: AppLanguage.ENGLISH
		val defs = snapshot.definitions.filter { matchesScope(it, options.scope) }
		val operationEntries = defs.map { def ->
			HelpOperationEntry(
				id = def.id,
				summary = def.summary,
				description = def.description,
				kind = def.kind.name.lowercase(Locale.ROOT),
				jobBacked = def.jobBacked,
			)
		}
		val ranked = HelpSearchIndex.search(
			query = query,
			language = appLanguage,
			kinds = HelpEntryKind.entries.toSet(),
			operations = operationEntries,
			includeUnopened = false,
			limit = 25,
		)

		if (options.json) {
			stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
				put("query", query)
				put("scope", options.scope)
				put("lang", appLanguage.tag)
				put("results", buildJsonArray {
					ranked.forEach { hit ->
						add(buildJsonObject {
							put("kind", hit.kind.key)
							put("id", hit.id)
							put("title", hit.title)
							put("snippet", hit.snippet)
							put("score", hit.score)
							put("operations", buildJsonArray { hit.operations.forEach { add(JsonPrimitive(it)) } })
							put("manual_pages", buildJsonArray { hit.manualPages.forEach { add(JsonPrimitive(it)) } })
						})
					}
				})
			}))
			return CLI_EXIT_OK
		}

		if (ranked.isEmpty()) {
			stdout.println("No results found for: $query")
			return CLI_EXIT_OK
		}
		stdout.println("Search results for \"$query\" (${ranked.size} shown):")
		stdout.println()
		ranked.forEach { hit ->
			val prefix = when (hit.kind) {
				HelpEntryKind.OPERATION -> "[op]    "
				HelpEntryKind.MANUAL -> "[manual]"
				HelpEntryKind.TUTORIAL -> "[tut]   "
			}
			stdout.println("  $prefix ${hit.id}" + if (hit.title != hit.id) " — ${hit.title}" else "")
			if (hit.snippet.isNotBlank()) stdout.println("           ${hit.snippet}")
		}
		return CLI_EXIT_OK
	}

	private fun renderGuide(
		snapshot: HelpSnapshot,
		options: Options,
		lang: String,
		stdout: PrintStream,
		stderr: PrintStream,
	): Int {
		val topic = options.topic
		if (topic == null || topic.equals("list", ignoreCase = true)) {
			val pages = snapshot.guides.listPages(lang)
			if (options.json) {
				stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
					put("lang", lang)
					put("pages", buildJsonArray {
						pages.forEach { p ->
							add(buildJsonObject {
								put("id", p.id)
								put("title", p.title)
							})
						}
					})
				}))
			} else {
				stdout.println("Built-in Manual Guides ($lang, ${pages.size} pages):")
				pages.forEach { p -> stdout.println("  %-32s %s".format(p.id, p.title)) }
			}
			return CLI_EXIT_OK
		}

		val page = snapshot.guides.findPage(topic, lang)
		if (page == null) {
			stderr.println("Guide page not found: '$topic'. Run `p2l help guide list` to see available pages.")
			return CLI_EXIT_USAGE_ERROR
		}
		printGuidePage(page, options.json, stdout)
		return CLI_EXIT_OK
	}

	private fun printGuidePage(page: HelpGuidePage, asJson: Boolean, stdout: PrintStream) {
		if (asJson) {
			stdout.println(PRETTY_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
				put("id", page.id)
				put("title", page.title)
				put("markdown", page.markdown)
				put("operations", buildJsonArray { page.operations.forEach { add(JsonPrimitive(it)) } })
			}))
			return
		}
		stdout.println("# ${page.title} (${page.id})")
		stdout.println()
		stdout.println(page.markdown.trim())
		if (page.operations.isNotEmpty()) {
			stdout.println()
			stdout.println("Related operations: ${page.operations.joinToString(", ")}")
		}
	}

	fun groupByDomain(definitions: List<WorkspaceOperationDefinition>): Map<String, List<WorkspaceOperationDefinition>> {
		val familyNames = AGENT_TOOL_FAMILIES.map { it.name }.sortedByDescending { it.length }
		val grouped = linkedMapOf<String, MutableList<WorkspaceOperationDefinition>>()
		for (def in definitions) {
			val domain = familyNames.firstOrNull { def.id.startsWith("${it}_") }
				?: def.id.substringBefore('_')
			grouped.getOrPut(domain) { mutableListOf() } += def
		}
		return grouped.toSortedMap()
	}

	private fun domainSummary(domain: String): String =
		AGENT_TOOL_FAMILIES.firstOrNull { it.name == domain }?.summary ?: when (domain) {
			"workspace" -> "Workspace overview, inspection, batched edits, and operation discovery."
			"layer" -> "Source layer placement, classification, tagging, replacement, and draw order."
			"material" -> "Material library import, resolution, splitting, and PNG/PSD export."
			"atlas" -> "Texture atlas inspection, packing, tile overrides, and page rendering."
			"rig" -> "Rig generation, deformation, warp creation, structure editing, and rig modules."
			"keyform" -> "Applying keyform values across parameters."
			"author" -> "High-level intent compilers for axes, physics, and authoring plans."
			"object" -> "Object lookup, renaming, ID conversion, and appearance editing."
			"canvas" -> "Canvas topology, weights, deformation, visibility, and warp controls."
			"mesh" -> "ArtMesh topology inspection and editing."
			"warp" -> "Warp deformer Bezier grid controls."
			"source" -> "Source image component splitting and depth segmentation."
			"paint" -> "Interactive source paint sessions."
			"preview" -> "Preview pose, playback, and physics toggles."
			"settings" -> "Workspace pipeline and generation settings."
			else -> "Operations in the '$domain' domain."
		}

	fun matchesScope(def: WorkspaceOperationDefinition, scope: String): Boolean {
		val capScope = AgentCapabilityScope.fromKey(scope) ?: AgentCapabilityScope.ALL
		return capScope.allows(def.capability)
	}

	private fun buildCliExample(opId: String, fields: List<io.github.psd2live.agent.AgentOperationField>): String {
		val required = fields.filter { it.required }.take(3)
		if (required.isEmpty()) return "p2l call $opId"
		val flags = required.joinToString(" ") { f ->
			val sample = when {
				f.type.startsWith("integer") -> "0"
				f.type.startsWith("number") -> "1.0"
				f.type == "boolean" -> "true"
				f.type.startsWith("array") -> "'[...]'"
				f.type.startsWith("object") -> "'{...}'"
				else -> "<${f.name}>"
			}
			"--${f.name} $sample"
		}
		return "p2l call $opId $flags"
	}

	private fun buildMcpGroupedExample(opId: String, doc: AgentOperationDoc?): String = when {
		doc == null -> "workspace_call(operation=\"$opId\", request={...})"
		doc.coreOperation == null -> "${doc.coreTool}(request={...})"
		doc.coreTool == "workspace_call" -> "workspace_call(operation=\"${doc.coreOperation}\", request={...})"
		else -> "${doc.coreTool}(op=\"${doc.coreOperation}\", request={...})"
	}

	private fun currentManualLang(): String = I18n.currentLanguage.tag

	/**
	 * Guide source backed directly by the unified neutral [HelpCatalog].
	 */
	object HelpCatalogGuideSource : HelpGuideSource {
		override fun listPages(lang: String): List<HelpGuidePage> {
			val appLanguage = AppLanguage.fromTag(lang) ?: AppLanguage.ENGLISH
			val texts = HelpCatalog.texts(appLanguage)
			return HelpCatalog.pages.filter { it.opens }.map { page ->
				val text = texts[page.id]
				HelpGuidePage(
					id = page.id,
					title = text?.title ?: page.id,
					markdown = text?.body.orEmpty(),
					operations = HelpCatalog.operations[page.id].orEmpty(),
				)
			}
		}

		override fun findPage(idOrTopic: String, lang: String): HelpGuidePage? {
			val needle = idOrTopic.trim().lowercase(Locale.ROOT)
			val pages = listPages(lang)
			return pages.firstOrNull { it.id.lowercase(Locale.ROOT) == needle }
				?: pages.firstOrNull { it.title.lowercase(Locale.ROOT) == needle }
				?: pages.firstOrNull { it.id.lowercase(Locale.ROOT).contains(needle) || it.title.lowercase(Locale.ROOT).contains(needle) }
		}

		override fun pagesForOperation(operationId: String): List<String> =
			HelpCatalog.pagesForOperation(operationId)
	}
}
