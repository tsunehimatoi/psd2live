/**
 * Verifies portable plugin dev artifact export retains exact transitive dependency locks
 * and rejects replacement or mismatched dependencies on installation.
 */
package io.github.psd2live.core.modifier

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.prefs.Preferences
import java.util.zip.ZipFile
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class PluginDevExportTest {
    @TempDir
    lateinit var root: Path

    private fun packageDirectory(id: String, version: String, dependency: String? = null): Path {
        val directory = Files.createDirectory(root.resolve("$id-$version"))
        val worker = byteArrayOf(1, 2, 3)
        Files.write(directory.resolve("worker"), worker)
        val manifest = ModifierPluginManifest(
            id = id, version = version, name = id,
            commands = mapOf(ModifierPluginStore.platform to listOf("worker")),
            files = mapOf("worker" to ModifierPluginStore.hash(worker)),
            algorithms = listOf(ModifierPluginAlgorithm("$id/algorithm", name = id,
                configSchema = Json.parseToJsonElement("""{"type":"object","properties":{},"additionalProperties":false}""") as JsonObject,
                defaults = JsonObject(emptyMap()))),
            dependencies = listOfNotNull(dependency?.let { ModifierPluginDependency(it) }),
        )
        Files.writeString(directory.resolve("plugin.json"), Json.encodeToString(ModifierPluginManifest.serializer(), manifest))
        return directory
    }

    @Test
    fun portableZipRetainsExactTransitiveLocksAndRejectsReplacement() {
        val preferences = Preferences.userRoot().node("psd2live-test/plugins/${java.util.UUID.randomUUID()}")
        try {
            val source = ModifierPluginStore(root.resolve("sender"), preferences.node("sender"))
            val target = ModifierPluginStore(root.resolve("receiver"), preferences.node("receiver"))
            val other = ModifierPluginStore(root.resolve("other"), preferences.node("other"))
            val baseV1 = packageDirectory("base", "1.0.0")
            val baseV2 = packageDirectory("base", "2.0.0")
            val middle = packageDirectory("middle", "1.0.0", "base")
            val consumer = packageDirectory("app", "1.0.0+dev.example", "middle")
            val base = source.install(baseV1.toString())
            val pinnedMiddle = source.install(middle.toString())
            val artifactStore = PluginDevArtifactStore.Store(root.resolve("dev-artifacts"))
            val artifact = artifactStore.seal(consumer, "test-source", listOf(pinnedMiddle.reference, base.reference))
            val archive = root.resolve("portable.zip")
            val pinned = artifactStore.export(artifact.artifactId, archive)
            assertEquals(artifact.packages.single(), pinned)
            assertEquals(PluginDevRetention.CANDIDATE, artifactStore.get(artifact.artifactId)?.retention)
            ZipFile(archive.toFile()).use { zip ->
                assertEquals(setOf("plugin.json", "worker"), zip.entries().asSequence().map { it.name }.toSet())
                assertContentEquals(Files.readAllBytes(consumer.resolve("plugin.json")), zip.getInputStream(zip.getEntry("plugin.json")).readAllBytes())
            }
            val before = Files.readAllBytes(archive)
            assertFails { artifactStore.export(artifact.artifactId, archive) }
            assertContentEquals(before, Files.readAllBytes(archive))

            target.install(baseV2.toString())
            assertFalse(target.resolution(pinned).available)
            val missingMiddle = assertFailsWith<IllegalArgumentException> { target.install(archive.toString()) }
            assertContains(missingMiddle.message.orEmpty(), "middle@${pinnedMiddle.reference.version} (SHA-256 ${pinnedMiddle.reference.digest})")
            assertEquals(listOf("base"), target.snapshot().map { it.reference.id })
            target.install(baseV1.toString())
            // Ordinary prebuilt directories continue to resolve against the current catalog.
            val wrongMiddle = target.install(middle.toString())
            assertNotEquals(pinnedMiddle.reference, wrongMiddle.reference)
            val mismatchedMiddle = assertFailsWith<IllegalArgumentException> { target.install(archive.toString()) }
            assertEquals(missingMiddle.message, mismatchedMiddle.message)

            other.install(baseV1.toString())
            other.install(middle.toString())
            other.install(baseV2.toString())
            assertEquals(pinned, other.inspect(archive.toString()).reference)
            assertEquals(pinned, other.install(archive.toString()).reference)
            assertEquals(pinned, other.install(archive.toString()).reference)
            assertEquals(pinned, ModifierPluginStore(other.root, preferences.node("other")).snapshot().single { it.reference.id == "app" }.reference)

            val existing = target.install(consumer.toString())
            assertEquals(pinned.digest, existing.reference.digest)
            assertFailsWith<IllegalArgumentException> { target.install(archive.toString()) }
            assertEquals(existing.reference, target.snapshot().single { it.reference.id == "app" }.reference)
        } finally {
            preferences.removeNode()
        }
    }
}
