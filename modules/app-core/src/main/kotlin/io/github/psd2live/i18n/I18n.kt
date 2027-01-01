/** Application-wide localization loader composing domain bundles and glossary term references. */
package io.github.psd2live.i18n

import io.github.psd2live.util.AppPreferences
import io.github.psd2live.util.runBestEffort
import java.text.MessageFormat
import java.util.Locale
import java.util.Properties

enum class AppLanguage(
	val tag: String,
	val locale: Locale,
	val displayNameKey: String,
	val bundleSuffix: String,
) {
	CHINESE("zh", Locale.SIMPLIFIED_CHINESE, "language.chinese", "_zh_CN"),
	ENGLISH("en", Locale.ENGLISH, "language.english", ""),
	JAPANESE("ja", Locale.JAPANESE, "language.japanese", "_ja"),
	KOREAN("ko", Locale.KOREAN, "language.korean", "_ko");

	companion object {
		fun fromTag(tag: String?): AppLanguage? {
			val language = tag?.trim()?.replace('_', '-')?.substringBefore('-')?.lowercase(Locale.ROOT)
			return entries.firstOrNull { it.tag == language }
		}

		fun fromLocale(locale: Locale): AppLanguage = fromTag(locale.language) ?: ENGLISH
	}
}

/**
 * Application-wide translations shared by UI, CLI, and pipeline diagnostics.
 *
 * Composes layered domain bundles (`common`, `tags`, `Messages`) together with canonical `term.*`
 * entries from `/i18n/glossary.json`, and expands `{term:<id>}` references before `MessageFormat`.
 */
object I18n {
	val DOMAIN_BUNDLES: List<String> = listOf("common", "tags", "Messages")
	private const val PREFERENCE_KEY = "language"
	private val TERM_PLACEHOLDER = Regex("""\{term:([a-z0-9_.]+)\}""")
	private val preferences by lazy { AppPreferences.userNodeForPackage(I18n::class.java) }

	private data class State(val language: AppLanguage, val entries: Map<String, String>)

	@Volatile
	private var state: State = preferredLanguage().let { State(it, loadMergedEntries(it)) }

	val currentLanguage: AppLanguage get() = state.language
	val supportedLanguages: List<AppLanguage> get() = AppLanguage.entries

	@Synchronized
	fun setLanguage(value: AppLanguage, persist: Boolean = true) {
		if (value != state.language) state = State(value, loadMergedEntries(value))
		if (persist) runBestEffort("I18n.setLanguage") { preferences.put(PREFERENCE_KEY, value.tag) }
	}

	fun text(key: String, vararg arguments: Any?): String {
		val snapshot = state
		val pattern = snapshot.entries[key] ?: return "!$key!"
		return if (arguments.isEmpty()) pattern else MessageFormat(pattern, snapshot.language.locale).format(arguments)
	}

	fun term(id: String): String = text("term.$id")

	fun hasKey(key: String): Boolean = state.entries.containsKey(key)

	/** Loads one domain properties file (e.g. `common`, `tags`, `Messages`) for [language] without fallback. */
	fun loadDomainProperties(domain: String, language: AppLanguage): Properties {
		val path = "/i18n/$domain${language.bundleSuffix}.properties"
		val stream = requireNotNull(I18n::class.java.getResourceAsStream(path)) {
			"Missing i18n resource: $path"
		}
		return Properties().also { props ->
			stream.reader(Charsets.UTF_8).use(props::load)
		}
	}

	/** Loads the merged dictionary (`term.*` from glossary + all [DOMAIN_BUNDLES]) with `{term:...}` expanded. */
	fun loadMergedEntries(language: AppLanguage): Map<String, String> {
		val raw = LinkedHashMap<String, String>()
		raw.putAll(I18nGlossary.termEntries(language))
		for (domain in DOMAIN_BUNDLES) {
			val props = loadDomainProperties(domain, language)
			for (name in props.stringPropertyNames()) {
				raw[name] = props.getProperty(name)
			}
		}
		val expanded = LinkedHashMap<String, String>(raw.size)
		for ((k, v) in raw) {
			expanded[k] = expandTermReferences(v, raw)
		}
		return expanded
	}

	private fun expandTermReferences(value: String, dict: Map<String, String>): String {
		if (!value.contains("{term:")) return value
		var current = value
		repeat(2) {
			if (!current.contains("{term:")) return current
			current = TERM_PLACEHOLDER.replace(current) { match ->
				val termId = match.groupValues[1]
				dict["term.$termId"] ?: match.value
			}
		}
		return current
	}

	private fun preferredLanguage(): AppLanguage {
		val saved = runCatching { preferences.get(PREFERENCE_KEY, null) }.getOrNull()
		return AppLanguage.fromTag(saved) ?: AppLanguage.fromLocale(Locale.getDefault())
	}
}

fun tr(key: String, vararg arguments: Any?): String = I18n.text(key, *arguments)

fun term(id: String): String = I18n.term(id)
