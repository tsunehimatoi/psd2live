/** UI-layer compatibility facade delegating manual and tutorial lookups to HelpCatalog. */
package io.github.psd2live.ui.state

import io.github.psd2live.help.HelpCatalog
import io.github.psd2live.i18n.AppLanguage

/**
 * UI-layer compatibility facade delegating all manual/tutorial parsing, language fallback, tree lookup,
 * and `mcp.txt` mapping to the neutral [HelpCatalog] single source of truth.
 */
internal object Manual {
	const val FIRST_MANUAL = HelpCatalog.FIRST_MANUAL
	const val WORKFLOW = HelpCatalog.WORKFLOW

	enum class Status(val labelKey: String) {
		SAME(HelpCatalog.Status.SAME.labelKey),
		DIFFERENT(HelpCatalog.Status.DIFFERENT.labelKey),
		EXCLUSIVE(HelpCatalog.Status.EXCLUSIVE.labelKey),
		MISSING(HelpCatalog.Status.MISSING.labelKey);

		internal fun toCatalog(): HelpCatalog.Status = HelpCatalog.Status.valueOf(name)

		companion object {
			internal fun fromCatalog(status: HelpCatalog.Status): Status = valueOf(status.name)
		}
	}

	enum class Root(val key: String, val cubismSite: String) {
		MANUAL(HelpCatalog.Root.MANUAL.key, HelpCatalog.Root.MANUAL.cubismSite),
		TUTORIALS(HelpCatalog.Root.TUTORIALS.key, HelpCatalog.Root.TUTORIALS.cubismSite);

		internal fun toCatalog(): HelpCatalog.Root = HelpCatalog.Root.valueOf(name)

		companion object {
			internal fun fromCatalog(root: HelpCatalog.Root): Root = valueOf(root.name)
		}
	}

	sealed interface Node {
		val id: String
	}

	data class Folder(override val id: String, val children: List<Node>) : Node

	data class Page(
		override val id: String,
		val root: Root,
		val status: Status,
		val cubism: String? = null,
		val embed: String? = null,
	) : Node {
		val opens: Boolean get() = status != Status.MISSING
	}

	data class Text(val title: String, val body: String)

	val trees: Map<Root, List<Node>> by lazy { HelpCatalog.trees.mapKeys { Root.fromCatalog(it.key) }.mapValues { it.value.map(::fromNode) } }

	val pages: List<Page> by lazy { HelpCatalog.pages.map(::fromPage) }

	fun page(id: String): Page? = HelpCatalog.page(id)?.let(::fromPage)

	fun ancestors(id: String): List<Folder> = HelpCatalog.ancestors(id).map { fromFolder(it) }

	fun readingOrder(root: Root): List<Page> = HelpCatalog.readingOrder(root.toCatalog()).map(::fromPage)

	fun flatten(nodes: List<Node>): List<Node> = nodes.flatMap { if (it is Folder) listOf(it) + flatten(it.children) else listOf(it) }

	fun texts(language: AppLanguage): Map<String, Text> = HelpCatalog.texts(language).mapValues { (_, t) -> Text(t.title, t.body) }

	val operations: Map<String, List<String>> get() = HelpCatalog.operations

	fun parseOperations(text: String): Map<String, List<String>> = HelpCatalog.parseOperations(text)

	fun read(tag: String): Map<String, Text> = HelpCatalog.read(tag).mapValues { (_, t) -> Text(t.title, t.body) }

	fun cubismUrl(page: Page, language: AppLanguage): String? = HelpCatalog.cubismUrl(
		HelpCatalog.Page(page.id, page.root.toCatalog(), page.status.toCatalog(), page.cubism, page.embed),
		language,
	)

	fun parseIndex(text: String): Map<Root, List<Node>> =
		HelpCatalog.parseIndex(text).mapKeys { Root.fromCatalog(it.key) }.mapValues { it.value.map(::fromNode) }

	fun parseTexts(text: String): Map<String, Text> =
		HelpCatalog.parseTexts(text).mapValues { (_, t) -> Text(t.title, t.body) }

	private fun fromNode(node: HelpCatalog.Node): Node = when (node) {
		is HelpCatalog.Folder -> fromFolder(node)
		is HelpCatalog.Page -> fromPage(node)
	}

	private fun fromFolder(folder: HelpCatalog.Folder): Folder = Folder(folder.id, folder.children.map(::fromNode))

	private fun fromPage(page: HelpCatalog.Page): Page = Page(
		id = page.id,
		root = Root.fromCatalog(page.root),
		status = Status.fromCatalog(page.status),
		cubism = page.cubism,
		embed = page.embed,
	)
}
