/** Loads and indexes the built-in multi-language manual, tutorial tree, and MCP operation links. */
package io.github.psd2live.help

import io.github.psd2live.i18n.AppLanguage

/**
 * Neutral, UI-free single source of truth for PSD2Live's built-in manual and tutorial catalog.
 *
 * The tree is language-neutral (`manual/index.txt`); each language's titles and pages are in `manual/<tag>/<root>.md`.
 * A language without a page falls back to English, then Chinese. Operation links live in `manual/mcp.txt`.
 */
object HelpCatalog {
	/** The manual's default opening page under "Before you begin". */
	const val FIRST_MANUAL = "get-started"

	/** The production flow page, which holds both step-by-step tutorial paths for the tutorial catalog. */
	const val WORKFLOW = "workflow"

	/** Canonical page IDs backing MCP documentation resources (`psd2live://docs/{workflows,glossary,errors}`). */
	const val MCP_WORKFLOWS_PAGE = "mcp-workflows"
	const val MCP_GLOSSARY_PAGE = "mcp-glossary"
	const val MCP_ERRORS_PAGE = "mcp-errors"

	/** How a page's feature compares with Cubism Editor. */
	enum class Status(val labelKey: String) {
		/** Works as in Cubism. */
		SAME("help.manual.status.same"),
		/** Does what Cubism does, by a noticeably different operation. */
		DIFFERENT("help.manual.status.different"),
		/** PSD2Live's own; Cubism has no such feature. */
		EXCLUSIVE("help.manual.status.exclusive"),
		/** In Cubism, not yet here: listed but cannot be opened. */
		MISSING("help.manual.status.missing"),
	}

	/** The two trees: the manual and the tutorials. */
	enum class Root(val key: String, val cubismSite: String) {
		MANUAL("manual", "cubism-editor-manual"),
		TUTORIALS("tutorials", "cubism-editor-tutorials"),
	}

	sealed interface Node {
		val id: String
	}

	data class Folder(override val id: String, val children: List<Node>) : Node

	/** A page. [cubism] is the slug of its Cubism counterpart; [embed] shows one of the help page's generated tables under its text. */
	data class Page(
		override val id: String,
		val root: Root,
		val status: Status,
		val cubism: String? = null,
		val embed: String? = null,
	) : Node {
		val opens: Boolean get() = status != Status.MISSING
	}

	/** A title and, for a page, its Markdown body. */
	data class Text(val title: String, val body: String)

	/** A heading section extracted from a page body. */
	data class Section(val heading: String, val level: Int, val body: String)

	val trees: Map<Root, List<Node>> by lazy { parseIndex(resource("/manual/index.txt") ?: "") }

	val pages: List<Page> by lazy { trees.values.flatMap { flatten(it) }.filterIsInstance<Page>() }

	private val pageById: Map<String, Page> by lazy { pages.associateBy { it.id } }

	fun page(id: String): Page? = pageById[id]

	/** The folders from the root down to [id], [id] not included. */
	fun ancestors(id: String): List<Folder> {
		for (tree in trees.values) {
			val found = mutableListOf<Folder>()
			if (findPath(tree, id, found)) return found
		}
		return emptyList()
	}

	/** The pages that open, in reading order, for the previous and next links. */
	fun readingOrder(root: Root): List<Page> = flatten(trees[root].orEmpty()).filterIsInstance<Page>().filter { it.opens }

	private fun findPath(nodes: List<Node>, id: String, path: MutableList<Folder>): Boolean {
		for (node in nodes) {
			if (node.id == id) return true
			if (node is Folder) {
				path += node
				if (findPath(node.children, id, path)) return true
				path.removeAt(path.lastIndex)
			}
		}
		return false
	}

	fun flatten(nodes: List<Node>): List<Node> = nodes.flatMap { if (it is Folder) listOf(it) + flatten(it.children) else listOf(it) }

	private val cache = mutableMapOf<AppLanguage, Map<String, Text>>()

	/** Every title and page in [language], falling back page by page to English and then Chinese. */
	fun texts(language: AppLanguage): Map<String, Text> = synchronized(cache) {
		cache.getOrPut(language) {
			val own = read(language.tag)
			val english = if (language == AppLanguage.ENGLISH) emptyMap() else read(AppLanguage.ENGLISH.tag)
			val chinese = if (language == AppLanguage.CHINESE) emptyMap() else read(AppLanguage.CHINESE.tag)
			chinese + english + own
		}
	}

	/** Title and body for a single entry [id] in [language] with fallback. */
	fun text(id: String, language: AppLanguage = AppLanguage.ENGLISH): Text? = texts(language)[id]

	/**
	 * Render an open page [id] as standalone Markdown (`# Title\n\nBody`).
	 * When [section] is non-blank, returns only the matching `##`/`###` section (case-insensitive exact or substring match),
	 * or `null` if no section matches.
	 */
	fun pageMarkdown(id: String, language: AppLanguage = AppLanguage.ENGLISH, section: String? = null): String? {
		val page = page(id)?.takeIf { it.opens } ?: return null
		val text = texts(language)[page.id] ?: return null
		val requestedSection = section?.trim()?.takeIf { it.isNotEmpty() }
		if (requestedSection == null) {
			return "# ${text.title}\n\n${text.body}".trim()
		}
		val allSections = sections(text.body)
		val matched = allSections.firstOrNull { it.heading.equals(requestedSection, ignoreCase = true) }
			?: allSections.firstOrNull { it.heading.contains(requestedSection, ignoreCase = true) }
			?: return null
		val prefix = "#".repeat(matched.level)
		return buildString {
			append("# ").append(text.title).append("\n\n")
			append(prefix).append(' ').append(matched.heading)
			if (matched.body.isNotBlank()) {
				append("\n\n").append(matched.body)
			}
		}.trim()
	}

	/** Extract `##` and `###` sections from a manual page body in document order. */
	fun sections(body: String): List<Section> {
		val result = mutableListOf<Section>()
		var currentHeading: String? = null
		var currentLevel = 2
		val content = StringBuilder()
		fun flush() {
			currentHeading?.let { heading ->
				result += Section(heading = heading, level = currentLevel, body = content.toString().trim('\n', ' '))
			}
			content.clear()
		}
		for (line in body.lineSequence()) {
			val trimmed = line.trim()
			when {
				trimmed.startsWith("### ") -> {
					flush()
					currentLevel = 3
					currentHeading = trimmed.removePrefix("### ").trim()
				}
				trimmed.startsWith("## ") -> {
					flush()
					currentLevel = 2
					currentHeading = trimmed.removePrefix("## ").trim()
				}
				currentHeading != null -> content.append(line).append('\n')
			}
		}
		flush()
		return result
	}

	/** Render a Markdown index of all open pages grouped by root and folder. */
	fun indexMarkdown(language: AppLanguage = AppLanguage.ENGLISH): String {
		val allTexts = texts(language)
		val out = StringBuilder()
		out.append("# PSD2Live Help Index\n")
		fun renderNodes(nodes: List<Node>, depth: Int) {
			val indent = "  ".repeat(depth)
			for (node in nodes) {
				val title = allTexts[node.id]?.title ?: node.id
				when (node) {
					is Folder -> {
						if (flatten(node.children).any { it is Page && it.opens }) {
							out.append("$indent- **$title** (`${node.id}`)\n")
							renderNodes(node.children, depth + 1)
						}
					}
					is Page -> if (node.opens) {
						out.append("$indent- `$title` — `${node.id}`\n")
					}
				}
			}
		}
		for (root in Root.entries) {
			out.append("\n## ").append(root.key.replaceFirstChar { it.uppercaseChar() }).append('\n')
			renderNodes(trees[root].orEmpty(), 0)
		}
		return out.toString().trim()
	}

	/**
	 * The MCP operations each page covers, from `manual/mcp.txt`: one `page-id: operation operation…` line per page. The
	 * page shows each operation's call and request fields as the running registry describes them.
	 */
	val operations: Map<String, List<String>> by lazy { parseOperations(resource("/manual/mcp.txt") ?: "") }

	/** Reverse index from MCP operation ID to the manual/tutorial page IDs that cover it, preserving index order. */
	val pagesByOperation: Map<String, List<String>> by lazy {
		val reverse = linkedMapOf<String, LinkedHashSet<String>>()
		operations.forEach { (pageId, opIds) ->
			opIds.forEach { opId ->
				reverse.getOrPut(opId) { linkedSetOf() }.add(pageId)
			}
		}
		reverse.mapValues { (_, pageIds) -> pageIds.toList() }
	}

	/** Manual/tutorial page IDs that reference [operationId] in `manual/mcp.txt`. */
	fun pagesForOperation(operationId: String): List<String> = pagesByOperation[operationId].orEmpty()

	fun parseOperations(text: String): Map<String, List<String>> = text.lineSequence()
		.map { it.substringBefore('#').trim() }
		.filter { it.contains(':') }
		.associate { line -> line.substringBefore(':').trim() to line.substringAfter(':').trim().split(Regex("\\s+")).filter { it.isNotEmpty() } }

	/** One language's own texts, nothing filled in from another. */
	fun read(tag: String): Map<String, Text> =
		Root.entries.mapNotNull { resource("/manual/$tag/${it.key}.md") }.fold(emptyMap()) { all, text -> all + parseTexts(text) }

	/** The Cubism page [page] corresponds to, in the reader's language where the Cubism site has one. */
	fun cubismUrl(page: Page, language: AppLanguage): String? {
		val slug = page.cubism ?: return null
		val prefix = when (language) {
			AppLanguage.CHINESE -> "/zh-CHS"
			AppLanguage.ENGLISH -> "/en"
			AppLanguage.JAPANESE -> ""
			AppLanguage.KOREAN -> "/ko"
		}
		return "https://docs.live2d.com$prefix/${page.root.cubismSite}/$slug/"
	}

	private fun resource(path: String): String? =
		HelpCatalog::class.java.getResourceAsStream(path)?.use { it.readBytes().decodeToString().replace("\r\n", "\n") }

	/**
	 * Reads the index: a `[manual]` or `[tutorials]` line starts a tree; under it each line is `+ id` for a folder or
	 * `- id status key=value…` for a page, nested by two-space indentation. `#` starts a comment.
	 */
	fun parseIndex(text: String): Map<Root, List<Node>> {
		class Open(val id: String?, val depth: Int, val children: MutableList<Node> = mutableListOf())
		val trees = linkedMapOf<Root, List<Node>>()
		var root: Root? = null
		val stack = ArrayDeque<Open>()
		fun closeTo(depth: Int) {
			while (stack.size > 1 && stack.last().depth >= depth) {
				val done = stack.removeLast()
				stack.last().children += Folder(done.id!!, done.children.toList())
			}
		}
		fun closeRoot() {
			closeTo(0)
			root?.let { trees[it] = stack.firstOrNull()?.children?.toList().orEmpty() }
			stack.clear()
		}
		for (raw in text.lineSequence()) {
			val line = raw.substringBefore('#').trimEnd()
			if (line.isBlank()) continue
			val trimmed = line.trimStart()
			if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
				closeRoot()
				val key = trimmed.removeSurrounding("[", "]")
				root = Root.entries.first { it.key == key }
				stack += Open(null, -1)
				continue
			}
			val depth = (line.length - trimmed.length) / 2
			val currentRoot = requireNotNull(root) { "manual index: \"$line\" before a tree" }
			closeTo(depth)
			val words = trimmed.substring(1).trim().split(Regex("\\s+"))
			when (trimmed.first()) {
				'+' -> stack += Open(words.first(), depth)
				'-' -> {
					val options = words.drop(2).associate { it.substringBefore('=') to it.substringAfter('=') }
					stack.last().children += Page(
						id = words[0],
						root = currentRoot,
						status = Status.valueOf(words[1].uppercase()),
						cubism = options["cubism"],
						embed = options["embed"],
					)
				}
				else -> error("manual index: \"$line\"")
			}
		}
		closeRoot()
		return trees
	}

	/** Reads a language file: `@@ id | Title` starts an entry, the lines up to the next one are its text. */
	fun parseTexts(text: String): Map<String, Text> {
		val out = linkedMapOf<String, Text>()
		var id: String? = null
		var title = ""
		val body = StringBuilder()
		fun close() {
			id?.let { out[it] = Text(title, body.toString().trim('\n', ' ')) }
			body.clear()
		}
		for (line in text.lineSequence()) {
			if (line.startsWith("@@ ")) {
				close()
				id = line.removePrefix("@@ ").substringBefore('|').trim()
				title = line.substringAfter('|', "").trim()
			} else if (id != null) {
				body.append(line).append('\n')
			}
		}
		close()
		return out
	}
}
