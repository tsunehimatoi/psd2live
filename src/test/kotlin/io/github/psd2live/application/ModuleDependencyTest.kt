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

    private fun dependencies(module: String): Set<String> {
        val build = if (module == ":") {
            root.resolve("build.gradle.kts")
        } else {
            root.resolve(module.removePrefix(":").replace(':', '/')).resolve("build.gradle.kts")
        }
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
            val sources = root.resolve(module.removePrefix(":")).resolve("src/main/kotlin")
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

    @Test fun umamoAndBridgeModulesAreCompletelyRemoved() {
        assertFalse(Files.exists(root.resolve("umamo")), "umamo/ directory must be removed")
        assertFalse(Files.exists(root.resolve("umamo-ir-bridge")), "umamo-ir-bridge/ directory must be removed")

        val settingsText = root.resolve("settings.gradle.kts").readText()
        val buildText = root.resolve("build.gradle.kts").readText()
        assertFalse(":umamo" in settingsText, "settings.gradle.kts still references :umamo")
        assertFalse(":umamo-ir-bridge" in settingsText, "settings.gradle.kts still references :umamo-ir-bridge")
        assertFalse(":umamo" in buildText, "build.gradle.kts still references :umamo")
        assertFalse(":umamo-ir-bridge" in buildText, "build.gradle.kts still references :umamo-ir-bridge")

        val forbidden = Regex("""\borg\.umamo\b|:umamo(?:-ir-bridge)?\b""")
        val sourceRoots = buildList {
            add(root.resolve("src"))
            for (subproject in listOf(
                "format-model",
                "format-compile",
                "format-eval",
                "algorithm-api",
                "algorithm-worker",
                "algorithms",
                "targets",
            )) {
                val path = root.resolve(subproject)
                if (Files.exists(path)) add(path)
            }
        }
        val offenders = mutableListOf<String>()
        for (srcRoot in sourceRoots) {
            Files.walk(srcRoot).use { paths ->
                paths.filter {
                    Files.isRegularFile(it) &&
                        (it.extension == "kt" || it.extension == "kts") &&
                        it.fileName.toString() != "ModuleDependencyTest.kt"
                }.forEach { file ->
                    val text = file.readText()
                    if (forbidden.containsMatchIn(text)) {
                        offenders += root.relativize(file).toString().replace('\\', '/')
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "Found leftover umamo references: $offenders")
    }
}
