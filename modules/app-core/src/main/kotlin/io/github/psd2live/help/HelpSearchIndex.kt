/** Provides deterministic keyword search across manual pages, tutorials, and operation documentation. */
package io.github.psd2live.help

import io.github.psd2live.i18n.AppLanguage
import java.util.Locale

/** Kind of entry returned by [HelpSearchIndex]. */
enum class HelpEntryKind(val key: String) {
	MANUAL("manual"),
	TUTORIAL("tutorial"),
	OPERATION("operation");

	companion object {
		fun parse(raw: String?): HelpEntryKind? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
			"manual", "page", "pages" -> MANUAL
			"tutorial", "tutorials" -> TUTORIAL
			"operation", "operations", "op", "tool", "tools" -> OPERATION
			else -> null
		}
	}
}

/**
 * Neutral projection of a workspace/MCP operation for [HelpSearchIndex], keeping `io.github.psd2live.help` free of
 * `application`, `agent`, and `ui` dependencies.
 */
data class HelpOperationEntry(
	val id: String,
	val summary: String,
	val description: String,
	val kind: String,
	val jobBacked: Boolean = false,
	val domain: String = id.substringBefore('_'),
	val manualPages: List<String> = HelpCatalog.pagesForOperation(id),
)

/** Ranked search hit across manual pages, tutorials, and operation documentation. */
data class HelpSearchHit(
	val id: String,
	val kind: HelpEntryKind,
	val title: String,
	val snippet: String,
	val score: Int,
	val root: HelpCatalog.Root? = null,
	val status: HelpCatalog.Status? = null,
	val opens: Boolean = true,
	val operations: List<String> = emptyList(),
	val manualPages: List<String> = emptyList(),
)

/**
 * Deterministic keyword search across [HelpCatalog] manual pages, tutorials, and caller-supplied operation docs.
 * Shared by GUI `HelpNav`, MCP `help_search`, and CLI `psd2live help search`.
 */
object HelpSearchIndex {
	private val whitespace = Regex("\\s+")
	private const val MAX_SNIPPET_LENGTH = 180

	fun search(
		query: String,
		language: AppLanguage = AppLanguage.ENGLISH,
		kinds: Set<HelpEntryKind> = HelpEntryKind.entries.toSet(),
		operations: List<HelpOperationEntry> = emptyList(),
		includeUnopened: Boolean = false,
		limit: Int = 20,
	): List<HelpSearchHit> {
		val phrase = query.trim().lowercase(Locale.ROOT)
		if (phrase.isEmpty() || kinds.isEmpty() || limit <= 0) return emptyList()
		val tokens = phrase.split(whitespace).filter { it.isNotEmpty() }.distinct()
		val hits = mutableListOf<HelpSearchHit>()

		if (HelpEntryKind.MANUAL in kinds || HelpEntryKind.TUTORIAL in kinds) {
			val texts = HelpCatalog.texts(language)
			for (page in HelpCatalog.pages) {
				if (!includeUnopened && !page.opens) continue
				val entryKind = if (page.root == HelpCatalog.Root.MANUAL) HelpEntryKind.MANUAL else HelpEntryKind.TUTORIAL
				if (entryKind !in kinds) continue
				val text = texts[page.id]
				val title = text?.title ?: page.id
				val body = text?.body.orEmpty()
				val linkedOps = HelpCatalog.operations[page.id].orEmpty()
				val score = scorePage(phrase, tokens, page.id, title, body, linkedOps)
				if (score > 0) {
					hits += HelpSearchHit(
						id = page.id,
						kind = entryKind,
						title = title,
						snippet = extractSnippet(body.ifBlank { title }, phrase, tokens),
						score = score,
						root = page.root,
						status = page.status,
						opens = page.opens,
						operations = linkedOps,
						manualPages = listOf(page.id),
					)
				}
			}
		}

		if (HelpEntryKind.OPERATION in kinds && operations.isNotEmpty()) {
			for (op in operations) {
				val score = scoreOperation(phrase, tokens, op)
				if (score > 0) {
					val sourceText = op.description.ifBlank { op.summary }
					hits += HelpSearchHit(
						id = op.id,
						kind = HelpEntryKind.OPERATION,
						title = op.id,
						snippet = extractSnippet(sourceText, phrase, tokens),
						score = score,
						operations = listOf(op.id),
						manualPages = op.manualPages,
					)
				}
			}
		}

		return hits
			.sortedWith(compareByDescending<HelpSearchHit> { it.score }.thenBy { it.kind.ordinal }.thenBy { it.id })
			.take(limit)
	}

	private fun scorePage(
		phrase: String,
		tokens: List<String>,
		id: String,
		title: String,
		body: String,
		linkedOps: List<String>,
	): Int {
		val idLower = id.lowercase(Locale.ROOT)
		val titleLower = title.lowercase(Locale.ROOT)
		val bodyLower = body.lowercase(Locale.ROOT)
		val opsLower = linkedOps.map { it.lowercase(Locale.ROOT) }
		var score = 0
		if (idLower == phrase) score += 120
		if (titleLower == phrase) score += 110
		if (phrase in idLower) score += 55
		if (phrase in titleLower) score += 50
		if (opsLower.any { it == phrase }) score += 80
		else if (opsLower.any { phrase in it }) score += 35
		if (phrase in bodyLower) score += 20

		var matchedTokens = 0
		for (token in tokens) {
			var tokenScore = 0
			if (token in idLower) tokenScore += 35
			if (token in titleLower) tokenScore += 30
			if (opsLower.any { token in it }) tokenScore += 22
			if (token in bodyLower) tokenScore += 10
			if (tokenScore > 0) {
				matchedTokens++
				score += tokenScore
			}
		}
		if (matchedTokens == 0) return 0
		if (tokens.size > 1 && matchedTokens == tokens.size) score += 45
		return score
	}

	private fun scoreOperation(phrase: String, tokens: List<String>, op: HelpOperationEntry): Int {
		val idLower = op.id.lowercase(Locale.ROOT)
		val domainLower = op.domain.lowercase(Locale.ROOT)
		val summaryLower = op.summary.lowercase(Locale.ROOT)
		val descLower = op.description.lowercase(Locale.ROOT)
		val pagesLower = op.manualPages.map { it.lowercase(Locale.ROOT) }
		var score = 0
		if (idLower == phrase) score += 130
		if (phrase in idLower) score += 60
		if (domainLower == phrase) score += 45
		if (phrase in summaryLower) score += 35
		if (phrase in descLower) score += 20

		var matchedTokens = 0
		for (token in tokens) {
			var tokenScore = 0
			if (token in idLower) tokenScore += 38
			if (token in domainLower) tokenScore += 18
			if (token in summaryLower) tokenScore += 22
			if (token in descLower) tokenScore += 10
			if (pagesLower.any { token in it }) tokenScore += 12
			if (tokenScore > 0) {
				matchedTokens++
				score += tokenScore
			}
		}
		if (matchedTokens == 0) return 0
		if (tokens.size > 1 && matchedTokens == tokens.size) score += 45
		return score
	}

	private fun extractSnippet(text: String, phrase: String, tokens: List<String>): String {
		val flat = text.replace(whitespace, " ").trim()
		if (flat.isEmpty()) return ""
		val lower = flat.lowercase(Locale.ROOT)
		val matchPos = lower.indexOf(phrase).takeIf { it >= 0 }
			?: tokens.firstNotNullOfOrNull { token -> lower.indexOf(token).takeIf { it >= 0 } }
			?: 0
		val start = (matchPos - 48).coerceAtLeast(0)
		val end = (start + MAX_SNIPPET_LENGTH).coerceAtMost(flat.length)
		val slice = flat.substring(start, end).trim()
		return buildString {
			if (start > 0) append("...")
			append(slice)
			if (end < flat.length) append("...")
		}
	}
}
