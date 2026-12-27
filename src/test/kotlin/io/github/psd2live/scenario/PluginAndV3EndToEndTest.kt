package io.github.psd2live.scenario

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceModifierUpgrade
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.ExternalArtifactRef
import io.github.psd2live.core.modifier.InProcessPluginRuntime
import io.github.psd2live.core.modifier.InstalledModifierPlugin
import io.github.psd2live.core.modifier.ModifierPluginAlgorithm
import io.github.psd2live.core.modifier.ModifierPluginManifest
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.ModifierPluginWorkers
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.PluginEmbedPolicy
import io.github.psd2live.core.modifier.PluginTrustRegistry
import io.github.psd2live.core.modifier.PluginTrustStatus
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.VerifiedPluginEntry
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectEmbeddedPlugins
import io.github.psd2live.project.ProjectPluginEmbedPolicy
import io.github.psd2live.project.WorkspaceCreateParameterRequest
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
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
import javax.imageio.ImageIO
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Stage 6.2 cross-machine / cross-version end-to-end regression suite covering:
 * - v3 archive embedding of lightweight thin plugins vs. declarative `external-only` heavy plugin refs;
 * - verified embedded plugin auto-allow and live in-process execution on a fresh machine;
 * - untrusted embedded plugin zero-execution materialized open, keep-materialized read-only path, and explicit user trust;
 * - multi-version plugin coexistence, explicit `modifier_upgrade`, and undo/redo rollback.
 */
@org.junit.jupiter.api.Tag("integration")
class PluginAndV3EndToEndTest {
    @TempDir
    lateinit var tempDir: Path

    private val json = Json { encodeDefaults = true }

    private fun isolatedPreferences(): Preferences =
        Preferences.userRoot().node("io.github.psd2live.test.v3-plugin-e2e.${UUID.randomUUID()}")

    private fun createPluginStore(
        name: String,
        bundledVerified: List<VerifiedPluginEntry> = emptyList(),
    ): ModifierPluginStore {
        val registry = PluginTrustRegistry(
            userTrustStorePath = tempDir.resolve("$name-trust.json"),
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

    private fun sampleRig(meshId: String = "mesh-0"): RigIR = RigIR(
        canvas = Canvas(width = 128f, height = 128f),
        parameters = emptyList(),
        meshes = listOf(
            Mesh(
                id = meshId,
                name = "Body",
                parent = null,
                geometry = MeshGeometry(
                    positions = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
                    uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
                    indices = Ints.values(0, 1, 2),
                ),
                offsets = null,
                opacity = 1f,
            ),
        ),
    )

    private fun writeSamplePng(name: String = "body.png"): Path {
        val pngPath = tempDir.resolve("${UUID.randomUUID()}-$name")
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                img.setRGB(x, y, 0xFF6699CC.toInt())
            }
        }
        ImageIO.write(img, "png", pngPath.toFile())
        return pngPath
    }

    private fun compileOpacityPluginZip(
        pluginId: String,
        version: String,
        algorithmType: String,
        entrypointClass: String,
        opacityValue: Float,
        nameTag: String,
        embedPolicy: String = PluginEmbedPolicy.AUTO,
        externalArtifacts: List<ExternalArtifactRef> = emptyList(),
        markerFile: Path? = null,
    ): Path {
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) {
            "JDK compiler is required for PluginAndV3EndToEndTest"
        }
        val workDir = Files.createTempDirectory(tempDir, "e2e-plugin-")
        val srcRoot = Files.createDirectories(workDir.resolve("src"))
        val classesDir = Files.createDirectories(workDir.resolve("classes"))

        val pkg = entrypointClass.substringBeforeLast('.')
        val simpleName = entrypointClass.substringAfterLast('.')
        val staticMarker = if (markerFile != null) {
            val escaped = markerFile.toAbsolutePath().toString().replace("\\", "\\\\")
            """
            static {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of("$escaped"), "static-init");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            """.trimIndent()
        } else {
            ""
        }
        val evalMarker = if (markerFile != null) {
            val escaped = markerFile.toAbsolutePath().toString().replace("\\", "\\\\")
            """
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of("$escaped"), "evaluated:$nameTag");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            """.trimIndent()
        } else {
            ""
        }

        val sourceFile = srcRoot.resolve(entrypointClass.replace('.', '/') + ".java")
        Files.createDirectories(sourceFile.parent)
        Files.writeString(
            sourceFile,
            """
            package $pkg;

            import io.github.psd2live.core.modifier.*;
            import io.github.psd2live.format.model.Mesh;
            import io.github.psd2live.format.model.RigIR;
            import kotlin.Unit;
            import kotlin.jvm.functions.Function0;
            import java.util.Collections;

            public final class $simpleName implements InProcessModifierModule {
                $staticMarker

                @Override
                public ModifierAlgorithmPlugin resolve(String algorithmType, int version) {
                    if (!"$algorithmType".equals(algorithmType) || version != 1) return null;
                    return new ReadingModifierAlgorithmPlugin() {
                        @Override
                        public ModifierModelChanges changes(
                            ModifierEvaluationInput input,
                            RigModifierInstance instance,
                            Function0<Unit> checkpoint
                        ) {
                            checkpoint.invoke();
                            $evalMarker
                            String targetId = instance.getTargets().get(0).getId();
                            Mesh before = input.mesh(targetId);
                            if (before == null) throw new IllegalStateException("Missing mesh: " + targetId);
                            Mesh after = before.copy(
                                before.getId(),
                                before.getName() + ":$nameTag",
                                before.getParent(),
                                before.getBlend(),
                                before.getAlphaBlend(),
                                before.getMaskedBy(),
                                before.getInvertMask(),
                                before.getGeometry(),
                                before.getOffsets(),
                                before.getChannels(),
                                before.getDrawOrder(),
                                ${opacityValue}f,
                                before.getMultiply(),
                                before.getScreen(),
                                before.getCulling(),
                                before.getVisible(),
                                before.getSelectable(),
                                before.getTextureSource(),
                                before.getPage(),
                                before.getTile(),
                                before.getShapes(),
                                before.getUserData(),
                                before.getInfluences()
                            );
                            ModifierObjectChanges<Mesh> meshChanges = new ModifierObjectChanges<>(
                                Collections.emptyList(),
                                Collections.singletonList(new ModifierObjectUpdate<>(before, after)),
                                Collections.emptyList(),
                                Collections.emptyList()
                            );
                            return new ModifierModelChanges(
                                new ModifierObjectChanges<>(),
                                new ModifierObjectChanges<>(),
                                new ModifierObjectChanges<>(),
                                meshChanges,
                                new ModifierObjectChanges<>(),
                                new ModifierObjectChanges<>(),
                                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                                Collections.emptyList(),
                                new ModifierObjectChanges<>(),
                                new ModifierObjectChanges<>()
                            );
                        }

                        @Override
                        public ModifierModelChanges changes(
                            RigIR input,
                            RigModifierInstance instance,
                            ModifierAlgorithmContext context,
                            Function0<Unit> checkpoint
                        ) {
                            return changes(new ModifierEvaluationInput(input, context), instance, checkpoint);
                        }

                        @Override
                        public RigIR evaluate(
                            RigIR input,
                            RigModifierInstance instance,
                            ModifierAlgorithmContext context,
                            Function0<Unit> checkpoint
                        ) {
                            return changes(input, instance, context, checkpoint).apply(input, checkpoint);
                        }

                        @Override
                        public RigIR evaluate(
                            RigIR input,
                            RigModifierInstance instance,
                            Function0<Unit> checkpoint
                        ) {
                            return evaluate(input, instance, ModifierAlgorithmContext.Companion.getEmpty(), checkpoint);
                        }
                    };
                }
            }
            """.trimIndent(),
        )

        val errOut = java.io.ByteArrayOutputStream()
        val exitCode = compiler.run(
            null,
            null,
            errOut,
            "-cp", System.getProperty("java.class.path"),
            "-d", classesDir.toString(),
            sourceFile.toString(),
        )
        assertEquals(0, exitCode, "javac failed: ${errOut.toString(Charsets.UTF_8)}")

        val jarPath = workDir.resolve("plugin.jar")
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

        val jarBytes = Files.readAllBytes(jarPath)
        val manifest = ModifierPluginManifest(
            protocol = 2,
            id = pluginId,
            version = version,
            name = "E2E Plugin $pluginId",
            commands = emptyMap(),
            files = mapOf("plugin.jar" to ModifierPluginStore.hash(jarBytes)),
            algorithms = listOf(
                ModifierPluginAlgorithm(
                    type = algorithmType,
                    version = 1,
                    name = "Opacity Shift",
                    targets = setOf("mesh"),
                    reads = setOf("mesh"),
                    writes = setOf("mesh"),
                    configSchema = JsonObject(emptyMap()),
                    defaults = JsonObject(emptyMap()),
                    contextVersion = 2,
                ),
            ),
            runtimeMode = InProcessPluginRuntime.RUNTIME_MODE,
            entrypointClass = entrypointClass,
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

    private suspend fun saveProjectReferencingPlugins(
        archivePath: Path,
        authorStore: ModifierPluginStore,
        modifiers: List<Triple<String, String, InstalledModifierPlugin>>,
        meshId: String = "mesh-0",
    ) {
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("author-ws-${UUID.randomUUID()}"),
            pluginStore = authorStore,
        ).use { host ->
            host.createLayoutProject(128, 128, discardUnsaved = true)
            val seedPath = tempDir.resolve("seed-${UUID.randomUUID()}.psd2live")
            host.saveCapture(seedPath)
            val baseDoc: WorkspaceDocument = host.repository.open(seedPath).use { it.history.head().snapshot }
            var stack = RigModifierStack()
            for ((instanceId, algorithmType, installed) in modifiers) {
                stack = stack.add(
                    type = algorithmType,
                    version = 1,
                    targets = listOf(ModifierTarget("mesh", meshId)),
                    id = instanceId,
                    plugin = installed.reference,
                )
            }
            val docWithPlugins = baseDoc.copy(
                rigEdits = baseDoc.rigEdits.copy(modifierStack = stack.toJson()),
            )
            val tree = WorkspaceHistoryTree(
                initialSnapshot = docWithPlugins,
                initialRevisionId = "rev-${UUID.randomUUID()}",
                initialSnapshotHash = "snap-${UUID.randomUUID()}",
            )
            val sourcePath = tempDir.resolve("source-${UUID.randomUUID()}.psd")
            Files.write(sourcePath, io.github.psd2live.codec.psd.PsdWriter.write(docWithPlugins.source))
            val expectation = host.captureProjectOpen(discardUnsaved = true)
            host.installProject(
                id = "proj-${UUID.randomUUID()}",
                file = null,
                source = sourcePath,
                state = HeadlessPresentation.View(),
                tree = tree,
                store = WorkspaceStore(tempDir.resolve("install-store-${UUID.randomUUID()}")),
                expectation = expectation,
                discardUnsaved = true,
            )
            host.saveCapture(archivePath)
        }
    }

    private fun evaluateInProcess(
        store: ModifierPluginStore,
        plugin: InstalledModifierPlugin,
        instanceId: String,
        algorithmType: String,
        meshId: String = "mesh-0",
    ): Mesh {
        val algorithm = plugin.manifest.algorithms.single { it.type == algorithmType }
        val instance = RigModifierInstance(
            id = instanceId,
            type = algorithmType,
            version = 1,
            targets = listOf(ModifierTarget("mesh", meshId)),
            config = JsonObject(emptyMap()),
            plugin = plugin.reference,
        )
        val result = ModifierPluginWorkers.evaluate(
            entry = plugin,
            algorithm = algorithm,
            rig = sampleRig(meshId),
            instance = instance,
            checkpoint = {},
            store = store,
        )
        return result.meshes.single { it.id == meshId }
    }

    @Test
    fun crossMachineV3VerifiedEmbeddedThinPluginRunsAndExternalOnlyRefSurfacesMissingHint(): Unit = runBlocking {
        val thinId = "com.example.e2e.thin"
        val thinAlg = "$thinId/tint"
        val heavyId = "com.example.e2e.heavy"
        val heavyAlg = "$heavyId/depth"
        val externalArtifact = ExternalArtifactRef(
            artifactId = "onnx-depth-weights-v2",
            sha256 = "d".repeat(64),
            sourceRef = "https://example.invalid/models/onnx-depth-weights-v2.onnx",
            sizeBytes = 180L * 1024L * 1024L,
            kind = "onnx-model",
        )

        // Machine A installs both a lightweight thin plugin and an external-only heavy plugin.
        val machineAStore = createPluginStore("machine-a-mixed")
        val thinZip = compileOpacityPluginZip(
            pluginId = thinId,
            version = "1.0.0",
            algorithmType = thinAlg,
            entrypointClass = "com.example.e2e.thin.ThinTintModule",
            opacityValue = 0.65f,
            nameTag = "thin-v1",
            embedPolicy = PluginEmbedPolicy.AUTO,
        )
        val heavyZip = compileOpacityPluginZip(
            pluginId = heavyId,
            version = "2.0.0",
            algorithmType = heavyAlg,
            entrypointClass = "com.example.e2e.heavy.HeavyDepthModule",
            opacityValue = 0.90f,
            nameTag = "heavy-v2",
            embedPolicy = PluginEmbedPolicy.EXTERNAL_ONLY,
            externalArtifacts = listOf(externalArtifact),
        )
        val thinInstalled = machineAStore.install(thinZip.toAbsolutePath().toString())
        val heavyInstalled = machineAStore.install(heavyZip.toAbsolutePath().toString())

        val archivePath = tempDir.resolve("cross-machine-mixed.psd2live")
        saveProjectReferencingPlugins(
            archivePath = archivePath,
            authorStore = machineAStore,
            modifiers = listOf(
                Triple("mod-thin", thinAlg, thinInstalled),
                Triple("mod-heavy", heavyAlg, heavyInstalled),
            ),
        )

        // Verify v3 archive embeds ONLY the lightweight thin plugin and records declarative metadata for external-only.
        ZipFile(archivePath.toFile()).use { zip ->
            val indexEntry = assertNotNull(zip.getEntry(ProjectEmbeddedPlugins.PLUGINS_INDEX))
            val descriptors = ProjectEmbeddedPlugins.decodeIndex(zip.getInputStream(indexEntry).use { it.readBytes() })
            assertEquals(2, descriptors.size)
            val thinDesc = descriptors.single { it.pluginId == thinId }
            val heavyDesc = descriptors.single { it.pluginId == heavyId }

            assertTrue(thinDesc.isEmbedded)
            val thinBlobPath = ProjectEmbeddedPlugins.entryPathForSha256(thinInstalled.reference.digest)
            assertEquals(thinBlobPath, thinDesc.entryPath)
            assertNotNull(zip.getEntry(thinBlobPath), "Expected embedded thin plugin blob at $thinBlobPath")

            assertFalse(heavyDesc.isEmbedded)
            assertNull(heavyDesc.entryPath)
            assertEquals(ProjectPluginEmbedPolicy.EXTERNAL_ONLY.wireValue, heavyDesc.embedPolicy)
            assertEquals(listOf("onnx-depth-weights-v2"), heavyDesc.externalArtifacts.map { it.artifactId })
            assertNull(
                zip.getEntry(ProjectEmbeddedPlugins.entryPathForSha256(heavyInstalled.reference.digest)),
                "external-only heavy plugin must never embed a .p2lplugin blob",
            )
        }

        // Machine B has a fresh isolated store without either plugin preinstalled,
        // but recognizes the lightweight thin plugin in its verified trust registry.
        val machineBStore = createPluginStore(
            name = "machine-b-verified",
            bundledVerified = listOf(
                VerifiedPluginEntry(
                    pluginId = thinId,
                    version = "1.0.0",
                    sha256 = thinInstalled.reference.digest,
                    publisher = "E2E Verified Publisher",
                    tier = VerifiedPluginEntry.TIER_COMMUNITY,
                ),
            ),
        )
        assertNull(machineBStore.findRunnable(thinInstalled.reference))
        assertNull(machineBStore.findRunnable(heavyInstalled.reference))

        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("machine-b-verified-ws"),
            pluginStore = machineBStore,
        ).use { host ->
            host.openProject(archivePath, discardUnsaved = true)

            assertNull(host.pendingUntrustedPlugins.value, "Verified embedded plugin must open without trust prompt")
            val resolvedThin = assertNotNull(
                machineBStore.findRunnable(thinInstalled.reference),
                "Verified embedded plugin should be runnable on Machine B",
            )
            assertNull(machineBStore.findRunnable(heavyInstalled.reference), "Missing external-only plugin must not be runnable")

            val externals = host.externalOnlyPlugins.value
            assertEquals(1, externals.size)
            val heavyStatus = externals.single()
            assertEquals(heavyId, heavyStatus.pluginId)
            assertEquals("2.0.0", heavyStatus.version)
            assertFalse(heavyStatus.installedLocally)
            assertEquals(listOf("onnx-depth-weights-v2"), heavyStatus.externalArtifacts.map { it.artifactId })

            // Execute the verified embedded thin plugin in-process on Machine B and verify its output.
            val transformed = evaluateInProcess(machineBStore, resolvedThin, "mod-thin", thinAlg)
            assertEquals(0.65f, transformed.opacity, 1e-4f)
            assertEquals("Body:thin-v1", transformed.name)
        }
    }

    @Test
    fun crossMachineV3UntrustedEmbeddedPluginZeroExecutionKeepMaterializedAndExplicitTrust(): Unit = runBlocking {
        val pluginId = "com.example.e2e.untrusted"
        val algorithmType = "$pluginId/probe"
        val markerFile = tempDir.resolve("untrusted-e2e-marker.txt")

        // Machine A saves a v3 project containing an untrusted embedded plugin without executing it.
        val machineAStore = createPluginStore("machine-a-untrusted")
        val pluginZip = compileOpacityPluginZip(
            pluginId = pluginId,
            version = "1.0.0",
            algorithmType = algorithmType,
            entrypointClass = "com.example.e2e.untrusted.UntrustedProbeModule",
            opacityValue = 0.42f,
            nameTag = "untrusted-v1",
            embedPolicy = PluginEmbedPolicy.AUTO,
            markerFile = markerFile,
        )
        val installed = machineAStore.install(pluginZip.toAbsolutePath().toString())
        val archivePath = tempDir.resolve("cross-machine-untrusted.psd2live")
        saveProjectReferencingPlugins(
            archivePath = archivePath,
            authorStore = machineAStore,
            modifiers = listOf(Triple("mod-untrusted", algorithmType, installed)),
        )
        assertFalse(Files.exists(markerFile), "Saving on Machine A must not execute plugin code")

        // Machine B (cautious user): opens in materialized mode with zero execution and keeps materialized.
        val cautiousStore = createPluginStore("machine-b-cautious")
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("machine-b-cautious-ws"),
            pluginStore = cautiousStore,
        ).use { host ->
            host.openProject(archivePath, discardUnsaved = true)

            assertFalse(Files.exists(markerFile), "Opening untrusted embedded plugin must execute zero code")
            assertNull(cautiousStore.findRunnable(installed.reference), "Untrusted plugin must remain non-runnable")
            val pending = assertNotNull(host.pendingUntrustedPlugins.value)
            assertEquals(1, pending.plugins.size)
            assertEquals(installed.reference.digest, pending.plugins.single().sha256)

            // Reject / keep materialized -> prompt clears, plugin remains non-runnable, zero execution.
            host.keepUntrustedPluginsMaterialized()
            assertNull(host.pendingUntrustedPlugins.value)
            assertNull(cautiousStore.findRunnable(installed.reference))
            assertFalse(Files.exists(markerFile), "Keeping materialized must still execute zero plugin code")
        }

        // Machine B' (trusting user): opens safely with zero execution, then explicitly trusts and executes cleanly.
        val trustingStore = createPluginStore("machine-b-trusting")
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("machine-b-trusting-ws"),
            pluginStore = trustingStore,
        ).use { host ->
            host.openProject(archivePath, discardUnsaved = true)

            assertFalse(Files.exists(markerFile), "Untrusted plugin must not execute before explicit trust")
            assertNotNull(host.pendingUntrustedPlugins.value)
            assertNull(trustingStore.findRunnable(installed.reference))

            val revBefore = trustingStore.revision.value
            host.trustEmbeddedPlugins(listOf(installed.reference.digest))

            assertNull(host.pendingUntrustedPlugins.value)
            assertTrue(trustingStore.revision.value > revBefore)
            assertEquals(
                PluginTrustStatus.USER_TRUSTED,
                trustingStore.trustRegistry.evaluateTrust(pluginId, "1.0.0", installed.reference.digest),
            )
            val resolved = assertNotNull(trustingStore.findRunnable(installed.reference))

            val transformed = evaluateInProcess(trustingStore, resolved, "mod-untrusted", algorithmType)
            assertEquals(0.42f, transformed.opacity, 1e-4f)
            assertEquals("Body:untrusted-v1", transformed.name)
            assertTrue(Files.exists(markerFile), "Trusted plugin must execute after user trust")
            assertEquals("evaluated:untrusted-v1", Files.readString(markerFile))
        }

        // Reopening on a new host backed by the same trustingStore honors persisted USER_TRUSTED without prompting.
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("machine-b-trusting-reopen-ws"),
            pluginStore = trustingStore,
        ).use { reopened ->
            reopened.openProject(archivePath, discardUnsaved = true)
            assertNull(reopened.pendingUntrustedPlugins.value, "Persisted user trust must not re-prompt on reopen")
            assertNotNull(trustingStore.findRunnable(installed.reference))
        }
    }

    @Test
    fun crossMachineMultiVersionCoexistenceExplicitModifierUpgradeAndUndoRedoRollback(): Unit = runBlocking {
        val pluginId = "com.example.e2e.versioned"
        val algorithmType = "$pluginId/opacity"

        val v1Zip = compileOpacityPluginZip(
            pluginId = pluginId,
            version = "1.0.0",
            algorithmType = algorithmType,
            entrypointClass = "com.example.e2e.versioned.VersionedModule",
            opacityValue = 0.35f,
            nameTag = "v1",
            embedPolicy = PluginEmbedPolicy.AUTO,
        )
        val v2Zip = compileOpacityPluginZip(
            pluginId = pluginId,
            version = "2.0.0",
            algorithmType = algorithmType,
            entrypointClass = "com.example.e2e.versioned.VersionedModule",
            opacityValue = 0.85f,
            nameTag = "v2",
            embedPolicy = PluginEmbedPolicy.AUTO,
        )

        // Machine A authors and saves a project pinned to v1.0.0.
        val machineAStore = createPluginStore("machine-a-v1")
        val v1Installed = machineAStore.install(v1Zip.toAbsolutePath().toString())
        val archivePath = tempDir.resolve("cross-version-v1.psd2live")
        saveProjectReferencingPlugins(
            archivePath = archivePath,
            authorStore = machineAStore,
            modifiers = listOf(Triple("mod-ver", algorithmType, v1Installed)),
        )

        // Machine B already has v2.0.0 installed locally, and verifies v1.0.0 in its trust registry.
        val machineBStore = createPluginStore(
            name = "machine-b-multi-version",
            bundledVerified = listOf(
                VerifiedPluginEntry(
                    pluginId = pluginId,
                    version = "1.0.0",
                    sha256 = v1Installed.reference.digest,
                    publisher = "E2E Verified Publisher",
                    tier = VerifiedPluginEntry.TIER_COMMUNITY,
                ),
            ),
        )
        val v2Installed = machineBStore.install(v2Zip.toAbsolutePath().toString())
        assertNotNull(machineBStore.findRunnable(v2Installed.reference))
        assertNull(machineBStore.findRunnable(v1Installed.reference))

        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("machine-b-multi-version-ws"),
            pluginStore = machineBStore,
        ).use { host ->
            host.openProject(archivePath, discardUnsaved = true)

            // Both v1.0.0 (embedded from Machine A) and v2.0.0 (preinstalled on Machine B) coexist side-by-side.
            val runnableV1 = assertNotNull(
                machineBStore.findRunnable(v1Installed.reference),
                "v1.0.0 must be runnable alongside v2.0.0",
            )
            val runnableV2 = assertNotNull(
                machineBStore.findRunnable(v2Installed.reference),
                "v2.0.0 must remain runnable alongside v1.0.0",
            )

            // Verify both versions execute independently in isolated classloaders with distinct behavior.
            val outV1 = evaluateInProcess(machineBStore, runnableV1, "mod-ver", algorithmType)
            val outV2 = evaluateInProcess(machineBStore, runnableV2, "mod-ver", algorithmType)
            assertEquals(0.35f, outV1.opacity, 1e-4f)
            assertEquals("Body:v1", outV1.name)
            assertEquals(0.85f, outV2.opacity, 1e-4f)
            assertEquals("Body:v2", outV2.name)

            // Opening must NOT silently auto-upgrade: upgrade candidate 1.0.0 -> 2.0.0 is detected explicitly.
            val candidates = host.availableModifierUpgrades(machineBStore)
            assertEquals(1, candidates.size)
            assertEquals("mod-ver", candidates.single().instanceId)
            assertEquals("1.0.0", candidates.single().currentRef.version)
            assertEquals("2.0.0", candidates.single().latestRef.version)

            // Apply explicit modifier_upgrade on the stack against machineBStore.
            val openedStack = RigModifierStack().add(
                type = algorithmType,
                version = 1,
                targets = listOf(ModifierTarget("mesh", "mesh-0")),
                id = "mod-ver",
                plugin = v1Installed.reference,
            )
            val upgradedStack = WorkspaceModifierUpgrade.apply(
                stack = openedStack,
                request = buildJsonObject {
                    put("instance_id", "mod-ver")
                    put("target_version", "2.0.0")
                },
                store = machineBStore,
            )
            assertEquals(v2Installed.reference, upgradedStack.instances.single().plugin)
            assertTrue(WorkspaceModifierUpgrade.detect(upgradedStack, machineBStore).isEmpty())
        }

        // Full WorkspaceHost modifier_upgrade + history undo/redo rollback end-to-end on a live rig.
        WorkspaceHost(
            presentation = HeadlessPresentation(),
            storeRoot = tempDir.resolve("host-upgrade-rollback-ws"),
        ).use { host ->
            val pngPath = writeSamplePng()
            val created = host.createArtwork(
                buildJsonObject {
                    put("width", 16)
                    put("height", 16)
                    put("discard_unsaved", true)
                    put(
                        "layers",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("name", "body")
                                    put("path", pngPath.toAbsolutePath().toString())
                                    put("x", 0)
                                    put("y", 0)
                                },
                            ),
                        ),
                    )
                },
            )
            val stateWithParam = requireNotNull(
                host.createParameter(
                    WorkspaceCreateParameterRequest(
                        id = "ParamInput",
                        expectedState = requireNotNull(created.state),
                        name = "Input",
                        min = -1f,
                        max = 1f,
                        default = 0f,
                    ),
                ).state,
            )
            val meshId = (host.listRigObjectSummaries()
                .first { (it["kind"] as? JsonPrimitive)?.content == "mesh" }
                .getValue("id") as JsonPrimitive).content

            val latestMotion = requireNotNull(BuiltinModifierPlugins.reference("motion", 1))
            val oldMotion = latestMotion.copy(version = "0.0.1", digest = "a".repeat(64))
            val clip = MotionClip(
                id = "e2e-clip",
                name = "E2E Motion",
                duration = 1f,
                curves = listOf(MotionCurve("ParamInput", listOf(MotionKey(0f, 0f), MotionKey(1f, 1f)))),
            )

            val added = host.applyDocumentEdits(
                state = stateWithParam,
                summary = "Add motion modifier",
                edits = listOf(
                    WorkspaceDocumentOperation(
                        "modifier_add",
                        buildJsonObject {
                            put("id", "e2e-m1")
                            put("type", "motion")
                            put("config", MotionClips.toJson(clip))
                            put(
                                "targets",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("kind", "mesh")
                                            put("id", meshId)
                                        },
                                    ),
                                ),
                            )
                        },
                    ),
                ),
                author = MutationAuthor.USER,
            )
            val pinned = host.applyDocumentEdits(
                state = requireNotNull(added.state),
                summary = "Pin older motion version",
                edits = listOf(
                    WorkspaceDocumentOperation(
                        "modifier_rebind",
                        buildJsonObject {
                            put("id", "e2e-m1")
                            put("plugin", json.encodeToJsonElement(ModifierPluginReference.serializer(), oldMotion))
                        },
                    ),
                ),
                author = MutationAuthor.USER,
            )
            assertTrue(pinned.applied)
            assertEquals(listOf("e2e-m1"), host.availableModifierUpgrades().map { it.instanceId })

            val headBeforeUpgrade = requireNotNull(host.currentHistoryHead())
            val upgradeCommit = host.upgradeModifier("e2e-m1", targetVersion = latestMotion.version)
            assertTrue(upgradeCommit.applied)
            val headAfterUpgrade = requireNotNull(host.currentHistoryHead())
            assertNotEquals(headBeforeUpgrade, headAfterUpgrade)
            assertTrue(host.availableModifierUpgrades().isEmpty())

            fun pinnedPluginJson(): JsonObject = host.modifierStack().getValue("entries").jsonArray
                .map { it.jsonObject }
                .first { it.getValue("id").jsonPrimitive.content == "e2e-m1" }
                .getValue("plugin").jsonObject

            assertEquals(latestMotion.version, pinnedPluginJson().getValue("version").jsonPrimitive.content)

            // Undo -> rolls back to pinned old version and restores upgrade availability.
            host.checkoutHistory(headBeforeUpgrade, MutationAuthor.USER)
            assertEquals(oldMotion.version, pinnedPluginJson().getValue("version").jsonPrimitive.content)
            assertEquals(listOf("e2e-m1"), host.availableModifierUpgrades().map { it.instanceId })

            // Redo -> restores upgraded version and clears upgrade availability.
            host.checkoutHistory(headAfterUpgrade, MutationAuthor.USER)
            assertEquals(latestMotion.version, pinnedPluginJson().getValue("version").jsonPrimitive.content)
            assertTrue(host.availableModifierUpgrades().isEmpty())
        }
    }
}
