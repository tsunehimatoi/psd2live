package io.github.psd2live.core.modifier

import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BundledAlgorithmFatJarTest {
    @Test
    fun fatJarContentAddressedBlobsRetainAndLoadAllBundledPluginsWithoutStandaloneClasspathJars() {
        val dir = Files.createTempDirectory("fat-jar-bundled-plugins-")
        val prefs = Preferences.userRoot().node("fat-jar-bundled-plugins/" + UUID.randomUUID())
        val runtime = InProcessPluginRuntime(shadowBaseDir = dir.resolve("shadow"))
        try {
            val allBundled = BundledAlgorithmArtifacts.artifacts
            assertTrue(allBundled.size >= 61, "Expected at least 61 bundled algorithm plugins, got ${allBundled.size}")

            // Build a fat-JAR simulation containing ONLY plugin.json manifests + deduplicated content-addressed blobs
            // (and a broken jar without blobs to prove classpath fallback is completely disabled).
            val missingBlobsJar = dir.resolve("missing-blobs.jar")
            val validFatJar = dir.resolve("headless-fat-sim.jar")
            val indexBytes = requireNotNull(
                BundledAlgorithmArtifacts::class.java.getResourceAsStream("/algorithm-plugins/index.txt")
            ).use { it.readAllBytes() }

            val uniqueBlobs = LinkedHashMap<String, ByteArray>()
            for (artifact in allBundled) {
                for ((name, digest) in artifact.manifest.files) {
                    uniqueBlobs.getOrPut(digest.lowercase()) {
                        requireNotNull(artifact.open(name)) { "Missing source payload ${artifact.resource}$name" }.use { it.readAllBytes() }
                    }
                }
            }

            fun writeJar(target: Path, includeBlobs: Boolean) {
                JarOutputStream(Files.newOutputStream(target).buffered()).use { jos ->
                    jos.putNextEntry(JarEntry("algorithm-plugins/index.txt").apply { time = 0L })
                    jos.write(indexBytes)
                    jos.closeEntry()
                    for (artifact in allBundled) {
                        val entryName = artifact.resource.removePrefix("/") + "plugin.json"
                        jos.putNextEntry(JarEntry(entryName).apply { time = 0L })
                        jos.write(artifact.bytes)
                        jos.closeEntry()
                    }
                    if (includeBlobs) {
                        for ((digest, bytes) in uniqueBlobs) {
                            jos.putNextEntry(JarEntry("algorithm-plugins/blobs/$digest").apply { time = 0L })
                            jos.write(bytes)
                            jos.closeEntry()
                        }
                    }
                }
            }

            writeJar(missingBlobsJar, includeBlobs = false)
            writeJar(validFatJar, includeBlobs = true)

            // 1. Without blobs and without standalone classpath JARs, retaining fails with "Missing bundled file".
            URLClassLoader(arrayOf(missingBlobsJar.toUri().toURL()), null).use { brokenLoader ->
                val brokenArtifacts = BundledAlgorithmArtifacts.loadArtifacts(
                    resourceOpener = { path -> brokenLoader.getResourceAsStream(path.removePrefix("/")) },
                    allowClasspathFallback = false,
                )
                val brokenStore = ModifierPluginStore(dir.resolve("broken-store"), prefs.node("broken"))
                val error = assertFailsWith<IllegalArgumentException> {
                    BundledAlgorithmArtifacts.retain(brokenStore, brokenArtifacts)
                }
                assertTrue(error.message.orEmpty().contains("Missing bundled file /algorithm-plugins/"))
            }

            // 2. With content-addressed blobs inside the fat JAR, all 61 plugins retain, pass SHA-256 verification,
            //    preserve exact reference digests, and load cleanly into InProcessPluginRuntime.
            URLClassLoader(arrayOf(validFatJar.toUri().toURL()), null).use { fatLoader ->
                val fatArtifacts = BundledAlgorithmArtifacts.loadArtifacts(
                    resourceOpener = { path -> fatLoader.getResourceAsStream(path.removePrefix("/")) },
                    allowClasspathFallback = false,
                )
                assertEquals(allBundled.map { it.reference }, fatArtifacts.map { it.reference })

                val store = ModifierPluginStore(dir.resolve("installed"), prefs.node("valid"))
                BundledAlgorithmArtifacts.retain(store, fatArtifacts)
                val installedByRef = store.snapshot().associateBy { it.reference }
                assertEquals(fatArtifacts.size, installedByRef.size)

                for (alias in listOf("eye", "face", "physics", "motion", "swing", "simulation", "geometry.bend", "shadow.cast")) {
                    val artifact = fatArtifacts.single { a -> a.manifest.algorithms.any { alias in it.aliases } }
                    val installed = assertNotNull(installedByRef[artifact.reference], "Not installed: $alias")
                    assertTrue(runtime.hotReload(installed, store), "Failed to load $alias from fat-JAR blob")
                }
            }
        } finally {
            runtime.close()
            runCatching { prefs.removeNode() }
            ModifierPluginStore.deleteTree(dir)
        }
    }

    @Test
    fun builtHeadlessJarEmbedsEveryBundledPluginPayloadWhenRequested() {
        val explicitPath = System.getProperty("psd2live.verifyHeadlessJar")?.takeIf { it.isNotBlank() } ?: return
        val headlessJar = Path.of(explicitPath)
        assertTrue(Files.isRegularFile(headlessJar), "Expected headless fat JAR at $headlessJar")
        val dir = Files.createTempDirectory("verify-headless-fat-jar-")
        val prefs = Preferences.userRoot().node("verify-headless-fat-jar/" + UUID.randomUUID())
        try {
            URLClassLoader(arrayOf(headlessJar.toUri().toURL()), null).use { fatLoader ->
                val fatArtifacts = BundledAlgorithmArtifacts.loadArtifacts(
                    resourceOpener = { path -> fatLoader.getResourceAsStream(path.removePrefix("/")) },
                    allowClasspathFallback = false,
                )
                assertTrue(fatArtifacts.size >= 61)
                val store = ModifierPluginStore(dir.resolve("installed"), prefs)
                BundledAlgorithmArtifacts.retain(store, fatArtifacts)
                assertEquals(fatArtifacts.size, store.snapshot().size)
            }
        } finally {
            runCatching { prefs.removeNode() }
            ModifierPluginStore.deleteTree(dir)
        }
    }
}
