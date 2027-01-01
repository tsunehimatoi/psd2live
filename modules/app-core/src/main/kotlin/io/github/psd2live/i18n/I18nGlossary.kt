/** Single-source-of-truth terminology registry loaded from /i18n/glossary.json. */
package io.github.psd2live.i18n

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class GlossaryTermLocale(
	val canonical: String,
	val plural: String? = null,
	val short: String? = null,
	val forbidden: List<String> = emptyList(),
)

@Serializable
data class GlossaryTerm(
	val id: String,
	val en: GlossaryTermLocale,
	val zh: GlossaryTermLocale,
	val ja: GlossaryTermLocale,
	val ko: GlossaryTermLocale,
) {
	fun forLanguage(language: AppLanguage): GlossaryTermLocale = when (language) {
		AppLanguage.ENGLISH -> en
		AppLanguage.CHINESE -> zh
		AppLanguage.JAPANESE -> ja
		AppLanguage.KOREAN -> ko
	}
}

@Serializable
data class GlossaryLocaleStyleRules(
	val forbiddenWholeWords: List<String> = emptyList(),
	val forbiddenSubstrings: List<String> = emptyList(),
)

@Serializable
data class GlossaryDocument(
	val version: Int,
	val description: String = "",
	val terms: List<GlossaryTerm> = emptyList(),
	val styleRules: Map<String, GlossaryLocaleStyleRules> = emptyMap(),
)

/**
 * Single-source-of-truth terminology registry backed by `/i18n/glossary.json`.
 *
 * Supplies canonical `term.<id>` (and optional `.plural` / `.short`) keys directly to [I18n] and
 * provides structured lint metadata for contract tests across UI bundles and documentation.
 */
object I18nGlossary {
	private const val RESOURCE_PATH = "/i18n/glossary.json"
	private val json = Json { ignoreUnknownKeys = false }

	val document: GlossaryDocument by lazy {
		val stream = requireNotNull(I18nGlossary::class.java.getResourceAsStream(RESOURCE_PATH)) {
			"Missing i18n glossary resource: $RESOURCE_PATH"
		}
		stream.bufferedReader(Charsets.UTF_8).use { reader ->
			json.decodeFromString<GlossaryDocument>(reader.readText())
		}
	}

	val termsById: Map<String, GlossaryTerm> by lazy {
		document.terms.associateBy { it.id }
	}

	fun termEntries(language: AppLanguage): Map<String, String> = buildMap {
		for (term in document.terms) {
			val locale = term.forLanguage(language)
			val anyPlural = AppLanguage.entries.any { term.forLanguage(it).plural != null }
			val anyShort = AppLanguage.entries.any { term.forLanguage(it).short != null }
			put("term.${term.id}", locale.canonical)
			if (anyPlural) put("term.${term.id}.plural", locale.plural ?: locale.canonical)
			if (anyShort) put("term.${term.id}.short", locale.short ?: locale.canonical)
		}
	}
}
