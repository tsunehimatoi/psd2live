/**
 * Tests v3 embedded plugin packaging, trust verification, materialized-only
 * handling for untrusted plugins, and external-only plugin hints on open.
 */
package io.github.psd2live.application

import io.github.psd2live.core.modifier.ExternalArtifactRef
import io.github.psd2live.core.modifier.InProcessPluginRuntime
import io.github.psd2live.core.modifier.InstalledModifierPlugin
import io.github.psd2live.core.modifier.ModifierPluginAlgorithm
import io.github.psd2live.core.modifier.ModifierPluginManifest
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.PluginEmbedPolicy
import io.github.psd2live.core.modifier.PluginTrustRegistry
import io.github.psd2live.core.modifier.PluginTrustStatus
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.VerifiedPluginEntry
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.ProjectEmbeddedPlugins
import io.github.psd2live.project.ProjectPluginEmbedPolicy
import io.github.psd2live.project.WorkspaceStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.prefs.Preferences
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class WorkspaceEmbeddedPluginTrustTest {
    @TempDir
    lateinit var tempDir: Path

    private val json = Json { encodeDefaults = true }

    private fun isolatedPreferences(): Preferences =
        Preferences.userRoot().node("io.github.psd2live.test.embedded-trust.${UUID.randomUUID()}")

    private fun createPluginStore(
        name: String,
        bundledVerified: List<VerifiedPluginEntry> = emptyList(),
    ): ModifierPluginStore {
        val trustPath = tempDir.resolve("$name-trust.json")
        val registry = PluginTrustRegistry(
            userTrustStorePath = trustPath,
            bundledEntries = bundledVerified,
            includeBundledOfficialBuiltins = false,
        )
        return ModifierPluginStore(
            root = tempDir.resolve("$name-plugins"),
            preferences = isolatedPreferences(),
            bundledWorkers = false,
            devArtifactResolver = { null },
            trustRegistry = registry,
        )
    }

    companion object {
        private val sharedNoopJarBytes: ByteArray by lazy {
            val tmp = Files.createTempDirectory("embedded-trust-jar-")
            tmp.toFile().deleteOnExit()
            Files.readAllBytes(compileInProcessJarStatic(tmp, "com.example.shared.NoopModule", null))
        }

        private fun compileInProcessJarStatic(
            workDir: Path,
            className: String,
            markerFile: Path? = null,
        ): Path {
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) {
                "JDK compiler is required for WorkspaceEmbeddedPluginTrustTest"
            }
            val buildDir = Files.createTempDirectory(workDir, "jar-build-")
            val srcRoot = Files.createDirectories(buildDir.resolve("src"))
            val classesDir = Files.createDirectories(buildDir.resolve("classes"))

            val pkg = className.substringBeforeLast('.')
            val simpleName = className.substringAfterLast('.')
            val staticInit = if (markerFile != null) {
                val escaped = markerFile.toAbsolutePath().toString().replace("\\", "\\\\")
                """
                static {
                    try {
                        java.nio.file.Files.writeString(java.nio.file.Path.of("$escaped"), "executed");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                """.trimIndent()
            } else {
                ""
            }

            val sourceFile = srcRoot.resolve(className.replace('.', '/') + ".java")
            Files.createDirectories(sourceFile.parent)
            Files.writeString(
                sourceFile,
                """
                package $pkg;

                import io.github.psd2live.core.modifier.*;

                public final class $simpleName implements InProcessModifierModule {
                    $staticInit

                    @Override
                    public ModifierAlgorithmPlugin resolve(String algorithmType, int version) {
                        return null;
                    }
                }
                """.trimIndent(),
            )

            val errOut = java.io.ByteArrayOutputStream()
            val args = listOf(
                "-cp", System.getProperty("java.class.path"),
                "-d", classesDir.toString(),
                sourceFile.toString(),
            )
            val exitCode = compiler.run(null, null, errOut, *args.toTypedArray())
            assertEquals(0, exitCode, "javac failed: ${errOut.toString(Charsets.UTF_8)}")

            val jarPath = buildDir.resolve("plugin.jar")
            JarOutputStream(Files.newOutputStream(jarPath)).use { jar ->
                Files.walk(classesDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                        val entryName = classesDir.relativize(file).toString().replace(File.separatorChar, '/')
                        jar.putNextEntry(JarEntry(entryName))
                        jar.write(Files.readAllBytes(file))
                        jar.closeEntry()
                    }
                }
            }
            return jarPath
        }
    }

    private fun buildPluginZip(
        pluginId: String,
        version: String,
        algorithmType: String,
        entrypointClass: String,
        embedPolicy: String = PluginEmbedPolicy.AUTO,
        externalArtifacts: List<ExternalArtifactRef> = emptyList(),
        markerFile: Path? = null,
    ): Path {
        val workDir = Files.createTempDirectory(tempDir, "pkg-src-")
        val (resolvedEntrypoint, jarBytes) = if (markerFile == null) {
            "com.example.shared.NoopModule" to sharedNoopJarBytes
        } else {
            entrypointClass to Files.readAllBytes(compileInProcessJarStatic(workDir, entrypointClass, markerFile))
        }
        val manifest = ModifierPluginManifest(
            protocol = 2,
            id = pluginId,
            version = version,
            name = "Test Plugin $pluginId",
            commands = emptyMap(),
            files = mapOf("plugin.jar" to ModifierPluginStore.hash(jarBytes)),
            algorithms = listOf(
                ModifierPluginAlgorithm(
                    type = algorithmType,
                    version = 1,
                    name = "Test Alg",
                    targets = setOf("mesh"),
                    reads = setOf("mesh"),
                    writes = setOf("mesh"),
                    configSchema = JsonObject(emptyMap()),
                    defaults = JsonObject(emptyMap()),
                    contextVersion = 2,
                )
            ),
            runtimeMode = InProcessPluginRuntime.RUNTIME_MODE,
            entrypointClass = resolvedEntrypoint,
            embedPolicy = embedPolicy,
            externalArtifacts = externalArtifacts,
        )
        val manifestBytes = json.encodeToString(ModifierPluginManifest.serializer(), manifest).encodeToByteArray()
        val zipPath = workDir.resolve("$pluginId-$version.zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("plugin.jar"))
            zip.write(jarBytes)
            zip.closeEntry()
        }
        return zipPath
    }

    private suspend fun saveProjectReferencingPlugin(
        archivePath: Path,
        authorStore: ModifierPluginStore,
        installed: InstalledModifierPlugin,
        algorithmType: String,
    ) {
        val synthetic = io.github.psd2live.project.SyntheticProject(tempDir.resolve("syn-${UUID.randomUUID()}"), layers = 1, size = 8, revisions = 1)
        val baseDoc = synthetic.tree.head().snapshot
        val stack = RigModifierStack().add(
            type = algorithmType,
            version = 1,
            targets = listOf(ModifierTarget("mesh", "mesh-0")),
            id = "mod-plugin-1",
            plugin = installed.reference,
        )
        val docWithPlugin = baseDoc.copy(
            rigEdits = baseDoc.rigEdits.copy(modifierStack = stack.toJson()),
        )
        val tree = WorkspaceHistoryTree(
            initialSnapshot = docWithPlugin,
            initialRevisionId = io.github.psd2live.project.WorkspaceRevisions.of(docWithPlugin),
            initialSnapshotHash = io.github.psd2live.project.WorkspaceRevisions.of(docWithPlugin),
        )
        val store = WorkspaceStore(tempDir.resolve("install-store-${UUID.randomUUID()}"))
        store.persistHistory("proj-embed", tree.state())
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("author-ws-${UUID.randomUUID()}"),
            pluginStore = authorStore,
        ).use { host ->
            val expectation = host.captureProjectOpen(discardUnsaved = true)
            host.installProject(
                id = "proj-embed",
                file = null,
                source = synthetic.source,
                state = HeadlessPresentation.View(),
                tree = tree,
                store = store,
                expectation = expectation,
                discardUnsaved = true,
            )
            host.saveCapture(archivePath)
        }
    }

    @Test
    fun v3SaveEmbedsThinPluginAndAutoAllowsVerifiedEmbeddedPluginOnOpen() = runBlocking {
        val pluginId = "com.example.thin"
        val version = "1.0.0"
        val algorithmType = "$pluginId/noop"
        val authorStore = createPluginStore("author-thin")
        val pluginZip = buildPluginZip(
            pluginId = pluginId,
            version = version,
            algorithmType = algorithmType,
            entrypointClass = "com.example.thin.ThinModule",
            embedPolicy = PluginEmbedPolicy.AUTO,
        )
        val installed = authorStore.install(pluginZip.toAbsolutePath().toString())
        val archivePath = tempDir.resolve("thin-verified.psd2live")

        saveProjectReferencingPlugin(archivePath, authorStore, installed, algorithmType)

        // Verify v3 archive embeds plugins/index.json and plugins/<sha256>.p2lplugin.
        ZipFile(archivePath.toFile()).use { zip ->
            val indexEntry = assertNotNull(zip.getEntry(ProjectEmbeddedPlugins.PLUGINS_INDEX))
            val descriptors = ProjectEmbeddedPlugins.decodeIndex(zip.getInputStream(indexEntry).use { it.readBytes() })
            assertEquals(1, descriptors.size)
            val desc = descriptors.single()
            assertEquals(pluginId, desc.pluginId)
            assertEquals(version, desc.version)
            assertEquals(installed.reference.digest, desc.sha256)
            assertTrue(desc.isEmbedded)
            val expectedBlobPath = ProjectEmbeddedPlugins.entryPathForSha256(installed.reference.digest)
            assertEquals(expectedBlobPath, desc.entryPath)
            assertNotNull(zip.getEntry(expectedBlobPath), "Expected embedded plugin blob at $expectedBlobPath")
        }

        // Open on a fresh machine where the plugin is NOT locally installed, but IS in the verified registry.
        val receiverStore = createPluginStore(
            name = "receiver-verified",
            bundledVerified = listOf(
                VerifiedPluginEntry(
                    pluginId = pluginId,
                    version = version,
                    sha256 = installed.reference.digest,
                    publisher = "Example Community",
                    tier = VerifiedPluginEntry.TIER_COMMUNITY,
                )
            ),
        )
        assertNull(receiverStore.findRunnable(installed.reference))

        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("receiver-verified-ws"),
            pluginStore = receiverStore,
        ).use { host ->
            host.openProject(archivePath, discardUnsaved = true)
            assertNull(host.pendingUntrustedPlugins.value, "Verified embedded plugin must auto-allow without prompt")
            val resolved = assertNotNull(receiverStore.findRunnable(installed.reference))
            assertEquals(installed.reference.digest, resolved.reference.digest)
        }
    }

    @Test
    fun untrustedEmbeddedPluginStaysMaterializedWithoutExecutingUntilTrusted() = runBlocking {
        val pluginId = "com.example.untrusted"
        val version = "1.0.0"
        val algorithmType = "$pluginId/probe"
        val markerFile = tempDir.resolve("untrusted-executed.marker")
        val authorStore = createPluginStore("author-untrusted")
        val pluginZip = buildPluginZip(
            pluginId = pluginId,
            version = version,
            algorithmType = algorithmType,
            entrypointClass = "com.example.untrusted.UntrustedModule",
            embedPolicy = PluginEmbedPolicy.AUTO,
            markerFile = markerFile,
        )
        val installed = authorStore.install(pluginZip.toAbsolutePath().toString())
        val archivePath = tempDir.resolve("untrusted-embedded.psd2live")

        saveProjectReferencingPlugin(archivePath, authorStore, installed, algorithmType)
        assertFalse(Files.exists(markerFile), "Saving must never execute plugin code")

        // Open on a fresh machine with an empty trust registry -> UNTRUSTED.
        val receiverStore = createPluginStore("receiver-untrusted")
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("receiver-untrusted-ws"),
            pluginStore = receiverStore,
        ).use { host ->
            host.openProject(archivePath, discardUnsaved = true)

            // Zero code execution and materialized-only state before user trust.
            assertFalse(Files.exists(markerFile), "Opening project with untrusted embedded plugin must never execute code")
            assertNull(receiverStore.findRunnable(installed.reference), "Untrusted embedded plugin must not be runnable")

            val pending = assertNotNull(host.pendingUntrustedPlugins.value)
            assertEquals(1, pending.plugins.size)
            val item = pending.plugins.single()
            assertEquals(pluginId, item.pluginId)
            assertEquals(version, item.version)
            assertEquals(installed.reference.digest, item.sha256)
            assertTrue(item.sizeBytes > 0L)

            val revBefore = receiverStore.revision.value
            host.trustEmbeddedPlugins(listOf(installed.reference.digest))

            assertNull(host.pendingUntrustedPlugins.value, "Pending prompt should clear after trusting")
            assertTrue(receiverStore.revision.value > revBefore, "Trusting embedded plugin must bump store revision")
            assertEquals(
                PluginTrustStatus.USER_TRUSTED,
                receiverStore.trustRegistry.evaluateTrust(pluginId, version, installed.reference.digest),
            )
            val resolved = assertNotNull(receiverStore.findRunnable(installed.reference))
            assertEquals(installed.reference.digest, resolved.reference.digest)
        }

        // Verify keepUntrustedPluginsMaterialized dismisses prompt while keeping plugin non-runnable.
        val cautiousStore = createPluginStore("receiver-cautious")
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("receiver-cautious-ws"),
            pluginStore = cautiousStore,
        ).use { host ->
            host.openProject(archivePath, discardUnsaved = true)
            assertNotNull(host.pendingUntrustedPlugins.value)
            host.keepUntrustedPluginsMaterialized()
            assertNull(host.pendingUntrustedPlugins.value)
            assertNull(cautiousStore.findRunnable(installed.reference))
            assertFalse(Files.exists(markerFile))
        }
    }

    @Test
    fun externalOnlyPluginNeverEmbedsBlobAndSurfacesMissingHintOnOpen() = runBlocking {
        val pluginId = "com.example.heavy"
        val version = "2.1.0"
        val algorithmType = "$pluginId/depth"
        val artifact = ExternalArtifactRef(
            artifactId = "onnx-depth-weights-v2",
            sha256 = "a".repeat(64),
            sourceRef = "https://example.invalid/models/onnx-depth-weights-v2.onnx",
            sizeBytes = 150L * 1024L * 1024L,
            kind = "onnx-model",
        )
        val authorStore = createPluginStore("author-heavy")
        val pluginZip = buildPluginZip(
            pluginId = pluginId,
            version = version,
            algorithmType = algorithmType,
            entrypointClass = "com.example.heavy.HeavyModule",
            embedPolicy = PluginEmbedPolicy.EXTERNAL_ONLY,
            externalArtifacts = listOf(artifact),
        )
        val installed = authorStore.install(pluginZip.toAbsolutePath().toString())
        val archivePath = tempDir.resolve("heavy-external-only.psd2live")

        saveProjectReferencingPlugin(archivePath, authorStore, installed, algorithmType)

        // Verify archive records declarative metadata only and NEVER embeds a .p2lplugin blob.
        ZipFile(archivePath.toFile()).use { zip ->
            val indexEntry = assertNotNull(zip.getEntry(ProjectEmbeddedPlugins.PLUGINS_INDEX))
            val descriptors = ProjectEmbeddedPlugins.decodeIndex(zip.getInputStream(indexEntry).use { it.readBytes() })
            assertEquals(1, descriptors.size)
            val desc = descriptors.single()
            assertEquals(pluginId, desc.pluginId)
            assertEquals(version, desc.version)
            assertEquals(installed.reference.digest, desc.sha256)
            assertFalse(desc.isEmbedded, "external-only plugin must never embed a blob")
            assertNull(desc.entryPath)
            assertEquals(ProjectPluginEmbedPolicy.EXTERNAL_ONLY.wireValue, desc.embedPolicy)
            assertEquals(listOf("onnx-depth-weights-v2"), desc.externalArtifacts.map { it.artifactId })
            val blobPath = ProjectEmbeddedPlugins.entryPathForSha256(installed.reference.digest)
            assertNull(zip.getEntry(blobPath), "Archive must not contain $blobPath for external-only plugin")
        }

        // Open on a machine without the heavy plugin installed.
        val receiverStore = createPluginStore("receiver-heavy")
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("receiver-heavy-ws"),
            pluginStore = receiverStore,
        ).use { host ->
            host.openProject(archivePath, discardUnsaved = true)
            assertNull(host.pendingUntrustedPlugins.value, "external-only plugin must not trigger untrusted embedded prompt")
            val externals = host.externalOnlyPlugins.value
            assertEquals(1, externals.size)
            val status = externals.single()
            assertEquals(pluginId, status.pluginId)
            assertEquals(version, status.version)
            assertFalse(status.installedLocally)
            assertEquals(listOf("onnx-depth-weights-v2"), status.externalArtifacts.map { it.artifactId })
        }
    }
}
