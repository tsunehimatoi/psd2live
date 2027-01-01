/** Architectural contract tests for the 3-layer i18n bundles, glossary interpolation, and UI string hygiene. */
package io.github.psd2live

import io.github.psd2live.core.LayerTags
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import io.github.psd2live.i18n.I18nGlossary
import io.github.psd2live.testing.SourceScanCache
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Permanent architectural gates for the 3-layer i18n system:
 * 1. Domain bundle parity (`common`, `tags`, `Messages`) with zero cross-domain duplicate keys.
 * 2. SSOT glossary (`i18n/glossary.json`) term loading, `{term:...}` interpolation, and forbidden-term lint.
 * 3. Complete coverage of `LayerTags.vocabulary`, `PartRole.worded`, `SemanticTag`, and `Side`.
 * 4. Static scan ensuring every literal `tr("...")` key in `src/main/kotlin` exists.
 * 5. Zero hardcoded CJK string literals in `ui/` Kotlin code.
 */
class I18nContractTest {
	companion object {
		private val mergedByLang: Map<AppLanguage, Map<String, String>> by lazy {
			AppLanguage.entries.associateWith { I18n.loadMergedEntries(it) }
		}
	}

	@Test
	fun domainBundlesHaveFourLanguageParityAndZeroCrossDomainCollisions() {
		for (domain in I18n.DOMAIN_BUNDLES) {
			val byLang = AppLanguage.entries.associateWith { I18n.loadDomainProperties(domain, it) }
			val reference = byLang.getValue(AppLanguage.ENGLISH).stringPropertyNames()
			assertTrue(reference.isNotEmpty(), "Domain bundle '$domain' must not be empty")
			for ((lang, props) in byLang) {
				val keys = props.stringPropertyNames()
				assertEquals(emptySet(), reference - keys, "$domain (${lang.tag}) is missing keys")
				assertEquals(emptySet(), keys - reference, "$domain (${lang.tag}) has extra keys not in English")
				val blanks = keys.filter { props.getProperty(it).isBlank() }
				assertEquals(emptyList(), blanks, "$domain (${lang.tag}) has blank values")
			}
		}

		// Ensure no key is duplicated across glossary term.* and domain bundles.
		for (lang in AppLanguage.entries) {
			val seen = HashMap<String, String>()
			val duplicates = mutableListOf<String>()
			for (k in I18nGlossary.termEntries(lang).keys) {
				seen[k] = "glossary"
			}
			for (domain in I18n.DOMAIN_BUNDLES) {
				for (k in I18n.loadDomainProperties(domain, lang).stringPropertyNames()) {
					val existing = seen.putIfAbsent(k, domain)
					if (existing != null) duplicates += "$k ($existing vs $domain)"
				}
			}
			assertEquals(emptyList(), duplicates, "Duplicate i18n keys across layers in ${lang.tag}")
		}
	}

	@Test
	fun glossaryTermsResolveAndForbiddenTermsAreAbsentFromAllBundles() {
		val glossary = I18nGlossary.document
		assertTrue(glossary.terms.isNotEmpty(), "glossary.json must define core terms")

		for (lang in AppLanguage.entries) {
			val merged = mergedByLang.getValue(lang)
			for (term in glossary.terms) {
				val expected = term.forLanguage(lang).canonical
				assertEquals(expected, merged["term.${term.id}"], "Missing term.${term.id} for ${lang.tag}")
			}

			val forbiddenSubstrings = buildSet {
				for (term in glossary.terms) addAll(term.forLanguage(lang).forbidden)
				glossary.styleRules[lang.tag]?.forbiddenSubstrings?.let(::addAll)
			}
			val forbiddenWholeWords = glossary.styleRules[lang.tag]?.forbiddenWholeWords.orEmpty()
				.map { word -> word to Regex("""\b${Regex.escape(word)}\b""", RegexOption.IGNORE_CASE) }

			val violations = mutableListOf<String>()
			for ((key, value) in merged) {
				if (key.startsWith("term.")) continue
				for (bad in forbiddenSubstrings) {
					if (bad.isNotEmpty() && value.contains(bad)) {
						violations += "${lang.tag} $key contains forbidden '$bad': $value"
					}
				}
				for ((word, rx) in forbiddenWholeWords) {
					if (rx.containsMatchIn(value)) {
						violations += "${lang.tag} $key contains non-standard spelling '$word': $value"
					}
				}
			}
			assertEquals(emptyList(), violations, "Terminology / spelling lint violations for ${lang.tag}")
		}

		// Verify GLOSSARY.md in all 4 languages matches canonical SSOT terms and contains no forbidden aliases in term column.
		val repoRoot = Path.of("").toAbsolutePath()
		val docsDir = repoRoot.resolve("docs")
		if (Files.isDirectory(docsDir)) {
			for (lang in AppLanguage.entries) {
				val glossaryMd = docsDir.resolve("${lang.tag}/guide/GLOSSARY.md")
				assertTrue(Files.isRegularFile(glossaryMd), "Missing $glossaryMd")
				val text = Files.readString(glossaryMd)
				for (term in listOf("art_mesh", "layer", "warp_deformer", "rotation_deformer", "texture_atlas", "glue", "clipping_mask", "hit_area")) {
					val canonical = I18nGlossary.termsById.getValue(term).forLanguage(lang).canonical
					assertTrue(
						text.contains(canonical),
						"${glossaryMd.fileName} (${lang.tag}) should contain canonical term '$canonical' for '$term'",
					)
				}
			}
		}
	}

	@Test
	fun everySemanticTagPartRoleAndSideHasFourLanguageTranslations() {
		for (lang in AppLanguage.entries) {
			val merged = mergedByLang.getValue(lang)
			val missingVocab = LayerTags.vocabulary.filter { merged["tag.word.$it"].isNullOrBlank() }
			assertEquals(emptyList(), missingVocab, "Missing tag.word.* keys in ${lang.tag}")

			val missingRoles = PartRole.worded.map { it.word }.filter { merged["tag.word.$it"].isNullOrBlank() }
			assertEquals(emptyList(), missingRoles, "Missing PartRole tag.word.* keys in ${lang.tag}")

			val missingSemantic = SemanticTag.entries.map { "semantic.${it.name.lowercase()}" }
				.filter { merged[it].isNullOrBlank() }
			assertEquals(emptyList(), missingSemantic, "Missing semantic.* keys in ${lang.tag}")

			val missingSides = Side.entries.map { "side.${it.name.lowercase()}" }
				.filter { merged[it].isNullOrBlank() }
			assertEquals(emptyList(), missingSides, "Missing side.* keys in ${lang.tag}")
		}
	}

	@Test
	fun everyLiteralTrCallInMainSourcesResolvesToAnExistingKey() {
		assertTrue(SourceScanCache.mainRoots.isNotEmpty(), "Expected main Kotlin roots to exist")
		val base = mergedByLang.getValue(AppLanguage.ENGLISH)
		// Match literal tr("a.b.c") or I18n.text("a.b.c") where the string is NOT followed by `+` concatenation.
		val literalTr = Regex("""\b(?:tr|I18n\.text)\(\s*"([a-zA-Z0-9_.-]+)"\s*(?:,|\))""")
		val missing = mutableListOf<String>()

		for ((file, text) in SourceScanCache.textByMainFile) {
			if (!text.contains("tr(") && !text.contains("I18n.text(")) continue
			text.lineSequence().forEachIndexed { idx, line ->
				if (!line.contains("tr(") && !line.contains("I18n.text(")) return@forEachIndexed
				val trimmed = line.trim()
				if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
				for (match in literalTr.findAll(line)) {
					val key = match.groupValues[1]
					if (key !in base) {
						missing += "${SourceScanCache.mainRelativePath(file)}:${idx + 1} -> $key"
					}
				}
			}
		}
		assertEquals(emptyList(), missing, "Unresolved literal tr(...) keys in src/main/kotlin")
	}

	@Test
	fun uiKotlinSourcesContainNoHardcodedCjkStringLiterals() {
		val uiKotlin = SourceScanCache.repoRoot.resolve("src/main/kotlin/io/github/psd2live/ui")
		assertTrue(Files.isDirectory(uiKotlin), "Expected ui kotlin directory to exist")
		val quotedCjk = Regex(""""([^"\n]*[\u4e00-\u9fff][^"\n]*)"""")
		val violations = mutableListOf<String>()

		for ((file, text) in SourceScanCache.textByMainFile) {
			if (!file.toAbsolutePath().normalize().startsWith(uiKotlin)) continue
			var hasCjk = false
			for (ch in text) {
				if (ch in '\u4e00'..'\u9fff') { hasCjk = true; break }
			}
			if (!hasCjk) continue
			var inBlockComment = false
			text.lineSequence().forEachIndexed { idx, rawLine ->
				val trimmed = rawLine.trim()
				if (trimmed.startsWith("/*")) inBlockComment = true
				if (inBlockComment) {
					if (trimmed.contains("*/")) inBlockComment = false
					return@forEachIndexed
				}
				if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
				if (!rawLine.contains('"')) return@forEachIndexed
				val codePart = rawLine.substringBefore("//")
				for (match in quotedCjk.findAll(codePart)) {
					violations += "${uiKotlin.relativize(file)}:${idx + 1} -> \"${match.groupValues[1]}\""
				}
			}
		}
		assertEquals(emptyList(), violations, "UI code must use tr(...) instead of hardcoded CJK literals")
	}

	@Test
	fun termHelperAndTermInterpolationResolvePerLanguage() {
		val prev = I18n.currentLanguage
		try {
			I18n.setLanguage(AppLanguage.CHINESE, persist = false)
			assertEquals("画元", I18n.term("art_mesh"))
			assertEquals("曲面变形器", I18n.term("warp_deformer"))
			assertEquals("纹理集", I18n.term("texture_atlas"))
			assertEquals("胶水", I18n.term("glue"))
			assertEquals("剪切 ID", I18n.term("clipping_id"))
			assertEquals("全选", I18n.text("common.selectAll"))
			assertEquals("反选", I18n.text("common.invertSelection"))
			assertEquals("高光", I18n.text("tag.word.highlight"))
			assertFalse(I18n.text("common.cancel").startsWith("!"))

			I18n.setLanguage(AppLanguage.ENGLISH, persist = false)
			assertEquals("ArtMesh", I18n.term("art_mesh"))
			assertEquals("Warp Deformer", I18n.term("warp_deformer"))
			assertEquals("Texture Atlas", I18n.term("texture_atlas"))
			assertEquals("Clipping ID", I18n.term("clipping_id"))
			assertEquals("Select All", I18n.text("common.selectAll"))
			assertEquals("Invert Selection", I18n.text("common.invertSelection"))
		} finally {
			I18n.setLanguage(prev, persist = false)
		}
	}
}
