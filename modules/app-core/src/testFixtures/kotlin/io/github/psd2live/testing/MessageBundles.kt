/**
 * Test helpers for loading merged i18n message bundles by locale and checking for missing or blank base keys.
 */
package io.github.psd2live.testing

import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import java.util.Properties

/** The message bundles under `i18n/`, the base (English) one first. */
val MESSAGE_BUNDLES = listOf("Messages", "Messages_zh_CN", "Messages_ja", "Messages_ko")

fun bundleLanguage(name: String): AppLanguage = when (name) {
	"Messages" -> AppLanguage.ENGLISH
	"Messages_zh_CN" -> AppLanguage.CHINESE
	"Messages_ja" -> AppLanguage.JAPANESE
	"Messages_ko" -> AppLanguage.KOREAN
	else -> error("Unknown message bundle name: $name")
}

/**
 * Full merged message bundle (`term.*` + `common` + `tags` + `Messages`) for the locale identified by [name],
 * without falling back to another locale.
 */
fun messageBundle(name: String = "Messages"): Properties = Properties().also { props ->
	val language = bundleLanguage(name)
	for ((k, v) in I18n.loadMergedEntries(language)) {
		props.setProperty(k, v)
	}
}

/**
 * The [keys] the base bundle lacks or leaves blank. CatalogContractsTest holds every locale to the base bundle's
 * keys, each with a value, so a key the base bundle has is in all of them.
 */
fun missingMessages(keys: Iterable<String>): List<String> {
	val base = messageBundle()
	return keys.filter { base.getProperty(it).isNullOrBlank() }
}
