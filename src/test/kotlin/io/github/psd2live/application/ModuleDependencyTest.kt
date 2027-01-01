/**
 * Verifies Gradle module boundaries: MIT contracts never reference GPL code,
 * generic algorithms exclude Cubism, and :app-core stays pure JVM headless.
 */
package io.github.psd2live.application

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModuleDependencyTest {
    private val root = Path.of("").toAbsolutePath().normalize()
    private val dependency = Regex("""project\(\s*(?:path\s*=\s*)?"(:[^\"]+)"""")
    private val includeAt = Regex("""includeAt\(\s*"(:[^"]+)"\s*,\s*"([^"]+)"\s*\)""")
    private val moduleDirs: Map<String, Path> by lazy {
        val settings = root.resolve("settings.gradle.kts").readText()
        includeAt.findAll(settings).associate { it.groupValues[1] to root.resolve(it.groupValues[2]) }
    }

    private fun moduleDir(module: String): Path =
        if (module == ":") root else moduleDirs[module] ?: root.resolve(module.removePrefix(":").replace(':', '/'))

    private fun dependencies(module: String): Set<String> {
        val build = moduleDir(module).resolve("build.gradle.kts")
        return dependency.findAll(build.readText()).map { it.groupValues[1] }.toSet()
    }

    private fun closure(module: String, seen: MutableSet<String> = mutableSetOf()): Set<String> {
        if (seen.add(module)) dependencies(module).forEach { closure(it, seen) }
        return seen
    }

    @Test fun genericAlgorithmsCannotPullCubismBackInTransitively() {
        for (module in listOf(":algorithms:binding", ":algorithms:swing", ":algorithms:simulation", ":algorithms:shadow")) {
            val dependencies = closure(module)
            assertContains(dependencies, ":format-eval")
            assertFalse(":umamo" in dependencies, "$module: $dependencies")
            assertFalse(":umamo-ir-bridge" in dependencies, "$module: $dependencies")
            assertFalse(dependencies.any { it.startsWith(":targets:") }, "$module: $dependencies")
        }
    }

    @Test fun neutralMitContractsCannotReferenceGplImplementations() {
        val allowed = setOf(":format-model", ":format-compile", ":algorithm-api", ":format-eval")
        for (module in allowed) {
            assertTrue(closure(module).all { it in allowed }, "$module: ${closure(module)}")
            val sources = moduleDir(module).resolve("src/main/kotlin")
            val forbidden = Regex("""org\.umamo|io\.github\.psd2live\.(bridge|targets|core|project|application|algorithms)\b""")
            Files.walk(sources).use { paths ->
                paths.filter { it.extension == "kt" }.forEach { file ->
                    // algorithm-api retains legacy public package names; a declaration is not a dependency.
                    val references = file.readText().replace(Regex("(?m)^package .*\\r?\\n"), "")
                    assertFalse(forbidden.containsMatchIn(references), "$file")
                }
            }
        }
    }

    @Test fun appCoreRemainsPureJvmWithoutComposeSkikoOrLwjgl() {
        val build = moduleDir(":app-core").resolve("build.gradle.kts").readText()
        val forbidden = listOf(
            "org.jetbrains.compose",
            "org.jetbrains.kotlin.plugin.compose",
            "org.jetbrains.skiko",
            "org.lwjgl",
            "jbr-api",
            "kotlinx-coroutines-swing",
        )
        for (marker in forbidden) {
            assertFalse(build.contains(marker), ":app-core must stay pure-JVM headless (found $marker)")
        }
        assertContains(dependencies(":"), ":app-core")
    }
}
