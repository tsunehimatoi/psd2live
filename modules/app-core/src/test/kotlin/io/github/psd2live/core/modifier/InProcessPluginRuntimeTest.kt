/**
 * Integration tests for [InProcessPluginRuntime] child-first isolation, multi-version
 * coexistence, zero-IPC evaluation, legacy worker fallback, and bundled plugin loading.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.prefs.Preferences
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class InProcessPluginRuntimeTest {
    companion object {
        private val minimalCp: String by lazy {
            val allCp = System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotBlank() }
            val filteredCp = allCp.filter { entry ->
                val lower = entry.lowercase()
                "algorithm-api" in lower || "format-model" in lower || "kotlin-stdlib" in lower ||
                    "kotlinx-serialization" in lower || lower.endsWith("classes\\kotlin\\main") ||
                    lower.endsWith("classes/kotlin/main")
            }
            (filteredCp.ifEmpty { allCp }).joinToString(File.pathSeparator)
        }

        private val compiledTemplates: Pair<ByteArray, Map<String, ByteArray>> by lazy {
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) {
                "JDK compiler is required for InProcessPluginRuntimeTest"
            }
            val buildDir = Files.createTempDirectory("thin-template-")
            try {
                val srcDir = Files.createDirectories(buildDir.resolve("src/com/example/isolated"))
                val classesDir = Files.createDirectories(buildDir.resolve("classes"))
                val helperSrc = srcDir.resolve("IsolatedHelper.java")
                Files.writeString(
                    helperSrc,
                    """
                    package com.example.isolated;

                    public final class IsolatedHelper {
                        public static final String TAG = "TAG_MARKER_00000".trim();
                        public static float opacity() {
                            return 0.1234567f;
                        }
                    }
                    """.trimIndent(),
                )
                val moduleSrc = srcDir.resolve("TestThinModule.java")
                Files.writeString(
                    moduleSrc,
                    """
                    package com.example.isolated;

                    import io.github.psd2live.core.modifier.*;
                    import io.github.psd2live.format.model.Mesh;
                    import io.github.psd2live.format.model.RigIR;
                    import kotlin.Unit;
                    import kotlin.jvm.functions.Function0;
                    import java.util.Collections;

                    public final class TestThinModule implements InProcessModifierModule {
                        @Override
                        public ModifierAlgorithmPlugin resolve(String algorithmType, int version) {
                            if (version != 1) return null;
                            return new ReadingModifierAlgorithmPlugin() {
                                @Override
                                public ModifierModelChanges changes(
                                    ModifierEvaluationInput input,
                                    RigModifierInstance instance,
                                    Function0<Unit> checkpoint
                                ) {
                                    checkpoint.invoke();
                                    String targetId = instance.getTargets().get(0).getId();
                                    Mesh before = input.mesh(targetId);
                                    if (before == null) throw new IllegalStateException("Missing mesh: " + targetId);
                                    Mesh after = before.copy(
                                        before.getId(),
                                        before.getName() + ":" + IsolatedHelper.TAG,
                                        before.getParent(),
                                        before.getBlend(),
                                        before.getAlphaBlend(),
                                        before.getMaskedBy(),
                                        before.getInvertMask(),
                                        before.getGeometry(),
                                        before.getOffsets(),
                                        before.getChannels(),
                                        before.getDrawOrder(),
                                        IsolatedHelper.opacity(),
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
                val result = compiler.run(null, null, errOut, "-cp", minimalCp, "-d", classesDir.toString(), helperSrc.toString(), moduleSrc.toString())
                assertEquals(0, result, "javac must succeed compiling thin plugin fixture: ${errOut.toString(Charsets.UTF_8)}")
                var helperBytes: ByteArray? = null
                val others = LinkedHashMap<String, ByteArray>()
                Files.walk(classesDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                        val entryName = classesDir.relativize(file).toString().replace(File.separatorChar, '/')
                        val bytes = Files.readAllBytes(file)
                        if (entryName == "com/example/isolated/IsolatedHelper.class") helperBytes = bytes
                        else others[entryName] = bytes
                    }
                }
                requireNotNull(helperBytes) to others
            } finally {
                ModifierPluginStore.deleteTree(buildDir)
            }
        }

        private fun patchBytes(data: ByteArray, needle: ByteArray, replacement: ByteArray) {
            require(needle.size == replacement.size)
            outer@ for (i in 0..data.size - needle.size) {
                for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
                replacement.copyInto(data, i)
                return
            }
            error("Marker not found in bytecode template")
        }
    }

    private fun compileThinPluginZip(
        workDir: Path,
        pluginId: String,
        version: String,
        algorithmType: String,
        opacityValue: Float,
        helperTag: String,
    ): Path {
        require(helperTag.length <= 16)
        val (helperTemplate, moduleClasses) = compiledTemplates
        val helperBytes = helperTemplate.copyOf()
        patchBytes(helperBytes, "TAG_MARKER_00000".toByteArray(Charsets.UTF_8), helperTag.padEnd(16, ' ').toByteArray(Charsets.UTF_8))
        patchBytes(
            helperBytes,
            java.nio.ByteBuffer.allocate(4).putFloat(0.1234567f).array(),
            java.nio.ByteBuffer.allocate(4).putFloat(opacityValue).array(),
        )
        val jarBytes = java.io.ByteArrayOutputStream().apply {
            JarOutputStream(this).use { jar ->
                jar.putNextEntry(JarEntry("com/example/isolated/IsolatedHelper.class").apply { time = 0L })
                jar.write(helperBytes)
                jar.closeEntry()
                for ((entryName, bytes) in moduleClasses) {
                    jar.putNextEntry(JarEntry(entryName).apply { time = 0L })
                    jar.write(bytes)
                    jar.closeEntry()
                }
            }
        }.toByteArray()
        val jarHash = ModifierPluginStore.hash(jarBytes)

        val manifestJson = """
            {
              "protocol": 1,
              "id": "$pluginId",
              "version": "$version",
              "name": "Test Thin Plugin $version",
              "runtimeMode": "jvm-inprocess-v1",
              "entrypointClass": "com.example.isolated.TestThinModule",
              "commands": {},
              "files": {"plugin.jar": "$jarHash"},
              "algorithms": [{
                "type": "$algorithmType",
                "version": 1,
                "name": "Thin Op $version",
                "targets": ["mesh"],
                "reads": ["mesh"],
                "writes": ["mesh"],
                "configSchema": {"type": "object"},
                "defaults": {}
              }]
            }
        """.trimIndent()

        val zipPath = workDir.resolve("${pluginId.replace('.', '_')}-$version.zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestJson.encodeToByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("plugin.jar"))
            zip.write(jarBytes)
            zip.closeEntry()
        }
        return zipPath
    }

    @Test
    fun childFirstIsolationMultiVersionCoexistenceZeroIpcAndCleanClose() {
        val dir = Files.createTempDirectory("inprocess-runtime-test-")
        val prefs = Preferences.userRoot().node("inprocess-runtime-test/" + UUID.randomUUID())
        val store = ModifierPluginStore(dir.resolve("installed"), prefs)
        val runtime = InProcessPluginRuntime(maxLoadedPlugins = 8)
        try {
            val zipV1 = compileThinPluginZip(dir, "thirdparty.iso", "1.0.0", "thirdparty.iso/op", 0.25f, "v1")
            val zipV2 = compileThinPluginZip(dir, "thirdparty.iso", "2.0.0", "thirdparty.iso/op", 0.75f, "v2")

            val pkgV1 = store.install(zipV1.toString())
            val pkgV2 = store.install(zipV2.toString())
            assertTrue(InProcessPluginRuntime.isInProcess(pkgV1.manifest))
            assertTrue(InProcessPluginRuntime.isInProcess(pkgV2.manifest))

            val rig = syntheticWorkerRig()
            val instV1 = RigModifierInstance("i1", "thirdparty.iso/op", 1, listOf(ModifierTarget("mesh", "m1")), plugin = pkgV1.reference)
            val instV2 = RigModifierInstance("i2", "thirdparty.iso/op", 1, listOf(ModifierTarget("mesh", "m1")), plugin = pkgV2.reference)

            val wasRecording = RigBuildProfile.recording
            RigBuildProfile.recording = true
            val measurement = try {
                RigBuildProfile.measure(RigBuildProfile.Operation("test", "rev", "cand", "inprocess", 0, 0)) {
                    val out1 = runtime.evaluate(pkgV1, pkgV1.manifest.algorithms.single(), rig, instV1, {}, store)
                    val out2 = runtime.evaluate(pkgV2, pkgV2.manifest.algorithms.single(), rig, instV2, {}, store)
                    // Second evaluation of v1 hits the in-process read cache!
                    val out1Cached = runtime.evaluate(pkgV1, pkgV1.manifest.algorithms.single(), rig, instV1, {}, store)
                    Triple(out1, out2, out1Cached)
                }
            } finally {
                RigBuildProfile.recording = wasRecording
            }

            val (out1, out2, out1Cached) = measurement.value
            // Multi-version coexistence in a single JVM: both v1 and v2 produce their own isolated outputs!
            assertEquals(0.25f, out1.meshes.single().opacity)
            assertEquals("m1:v1", out1.meshes.single().name)
            assertEquals(0.75f, out2.meshes.single().opacity)
            assertEquals("m1:v2", out2.meshes.single().name)
            assertEquals(out1, out1Cached)

            // Zero IPC: in-process evaluations ran, zero external worker evaluations ran.
            assertEquals(2L, measurement.stages["plugin inprocess evaluations"]?.second ?: 0L)
            assertEquals(1L, measurement.stages["plugin inprocess read cache hits"]?.second ?: 0L)
            assertEquals(0L, measurement.stages["plugin worker evaluations"]?.second ?: 0L)

            // Child-first isolation: v1 and v2 have distinct PluginClassLoaders, each loaded its own IsolatedHelper,
            // while frozen host ABI classes (RigIR, InProcessModifierModule) share parent identity.
            val loaderV1 = assertNotNull(runtime.classLoaderFor(pkgV1.reference))
            val loaderV2 = assertNotNull(runtime.classLoaderFor(pkgV2.reference))
            assertNotSame(loaderV1, loaderV2)

            val helperV1 = loaderV1.loadClass("com.example.isolated.IsolatedHelper")
            val helperV2 = loaderV2.loadClass("com.example.isolated.IsolatedHelper")
            assertSame(loaderV1, helperV1.classLoader)
            assertSame(loaderV2, helperV2.classLoader)
            assertNotSame(helperV1, helperV2)
            assertEquals("v1", helperV1.getField("TAG").get(null))
            assertEquals("v2", helperV2.getField("TAG").get(null))

            assertSame(RigIR::class.java, loaderV1.loadClass(RigIR::class.java.name))
            assertSame(InProcessModifierModule::class.java, loaderV1.loadClass(InProcessModifierModule::class.java.name))
            assertFalse(loaderV1.isClosed)
            assertFalse(loaderV2.isClosed)

            // Clean ClassLoader.close() on eviction and runtime close (no Windows file handle leaks).
            runtime.evict(pkgV1.reference)
            assertTrue(loaderV1.isClosed)
            assertNull(runtime.classLoaderFor(pkgV1.reference))
            assertFalse(loaderV2.isClosed)

            // Uninstall pkgV1 immediately deletes its JAR on Windows without file lock errors.
            store.uninstall(pkgV1.reference)
            assertFalse(Files.exists(pkgV1.directory))

            runtime.close()
            assertTrue(loaderV2.isClosed)
            assertTrue(runtime.loadedReferences().isEmpty())
            store.uninstall(pkgV2.reference)
            assertFalse(Files.exists(pkgV2.directory))
        } finally {
            runtime.close()
            prefs.removeNode()
            ModifierPluginStore.deleteTree(dir)
        }
    }

    @Test
    fun legacyManifestWithoutRuntimeModeFallsBackToExternalWorker() {
        val dir = Files.createTempDirectory("legacy-worker-fallback-")
        val prefs = Preferences.userRoot().node("legacy-worker-fallback/" + UUID.randomUUID())
        val store = ModifierPluginStore(dir.resolve("installed"), prefs)
        var ref: ModifierPluginReference? = null
        try {
            val zip = createSyntheticPluginZip(dir, "shared.one", "shared.one/op", 1, protocol = 2)
            val installed = store.install(zip.toString())
            ref = installed.reference
            assertNull(installed.manifest.runtimeMode)
            assertFalse(InProcessPluginRuntime.isInProcess(installed.manifest))

            val instance = RigModifierInstance(
                id = "legacy-1",
                type = "shared.one/op",
                version = 1,
                targets = listOf(ModifierTarget("mesh", "m1")),
                config = buildJsonObject { },
                plugin = installed.reference,
            )
            val result = ModifierPluginWorkers.evaluate(
                installed,
                installed.manifest.algorithms.single(),
                syntheticWorkerRig(),
                instance,
                {},
                store,
            )
            assertEquals(0.25f, result.meshes.single().opacity)
        } finally {
            ref?.let(ModifierPluginWorkers::stop)
            prefs.removeNode()
            ModifierPluginStore.deleteTree(dir)
        }
    }

    @Test
    fun hostAbiMatchesExactAlgorithmApiAndIsolatesEveryBundledPlugin() {
        // Exact :algorithm-api contracts (including shared physics ABI types) delegate parent-first.
        assertTrue(InProcessPluginRuntime.isHostAbiClass(InProcessModifierModule::class.java.name))
        assertTrue(InProcessPluginRuntime.isHostAbiClass(RigModifierInstance::class.java.name))
        assertTrue(InProcessPluginRuntime.isHostAbiClass("io.github.psd2live.algorithms.physics.PhysicsGroups"))
        assertTrue(InProcessPluginRuntime.isHostAbiClass("io.github.psd2live.algorithms.physics.RigPhysicsEdit"))
        assertTrue(InProcessPluginRuntime.isHostAbiClass("io.github.psd2live.algorithms.physics.PhysicsInput"))

        // Host-internal core.modifier classes and plugin implementations are NOT host ABI.
        assertFalse(InProcessPluginRuntime.isHostAbiClass(InProcessPluginRuntime::class.java.name))
        assertFalse(InProcessPluginRuntime.isHostAbiClass(ModifierPluginStore::class.java.name))
        assertFalse(InProcessPluginRuntime.isHostAbiClass("io.github.psd2live.core.modifier.SimulationInput"))
        assertFalse(InProcessPluginRuntime.isHostAbiClass("io.github.psd2live.core.modifier.SimulationInput\$Companion"))
        assertFalse(InProcessPluginRuntime.isHostAbiClass("io.github.psd2live.core.modifier.RigSimulationWeights"))
        assertFalse(InProcessPluginRuntime.isHostAbiClass("io.github.psd2live.algorithms.physics.PhysicsPluginModule"))
        assertFalse(InProcessPluginRuntime.isHostAbiClass("io.github.psd2live.algorithms.physics.PendulumAlgorithm"))

        val artifacts = listOf("physics", "motion", "face", "swing", "simulation", "geometry.bend", "shadow.world")
            .map { alias -> assertNotNull(BundledAlgorithmArtifacts.find(alias, 1), "Missing bundled $alias") }

        val dir = Files.createTempDirectory("all-bundled-inprocess-")
        val prefs = Preferences.userRoot().node("all-bundled-inprocess/" + UUID.randomUUID())
        val store = ModifierPluginStore(dir.resolve("installed"), prefs)
        val runtime = InProcessPluginRuntime(shadowBaseDir = dir.resolve("shadow"))
        try {
            BundledAlgorithmArtifacts.retain(store, artifacts)
            val installedByRef = store.snapshot().associateBy { it.reference }
            for (artifact in artifacts) {
                assertEquals(InProcessPluginRuntime.RUNTIME_MODE, artifact.manifest.runtimeMode, "Expected thin-JAR in-process runtimeMode for ${artifact.manifest.id}")
                val installed = assertNotNull(installedByRef[artifact.reference])
                // No bundled plugin JAR may package any class that collides with the frozen host ABI.
                for (jarRel in installed.manifest.files.keys.filter { it.endsWith(".jar", ignoreCase = true) }) {
                    java.util.jar.JarFile(installed.directory.resolve(jarRel).toFile()).use { jar ->
                        val entries = jar.entries()
                        while (entries.hasMoreElements()) {
                            val name = entries.nextElement().name
                            if (!name.endsWith(".class") || name == "module-info.class") continue
                            val className = name.removeSuffix(".class").replace('/', '.')
                            assertFalse(
                                InProcessPluginRuntime.isHostAbiClass(className),
                                "Bundled plugin ${installed.reference.id} ($jarRel) collides with host ABI class: $className",
                            )
                        }
                    }
                }

                // Every bundled plugin loads its entrypoint child-first in its own PluginClassLoader.
                assertTrue(runtime.hotReload(installed, store))
                val loader = assertNotNull(runtime.classLoaderFor(installed.reference))
                val entrypoint = assertNotNull(installed.manifest.entrypointClass)
                assertNotEquals("", entrypoint)
                val loadedEntrypoint = loader.loadClass(entrypoint)
                assertSame(
                    loader,
                    loadedEntrypoint.classLoader,
                    "Expected ${installed.reference.id} entrypoint $entrypoint to be isolated in PluginClassLoader",
                )
            }

            // End-to-end in-process evaluation of the isolated physics plugin sharing host PhysicsGroups ABI.
            val physicsArtifact = artifacts.first { it.manifest.algorithms.any { a -> "physics" in a.aliases } }
            val physicsInstalled = assertNotNull(installedByRef[physicsArtifact.reference])
            val physicsLoader = assertNotNull(runtime.classLoaderFor(physicsInstalled.reference))
            assertSame(
                physicsLoader,
                physicsLoader.loadClass("io.github.psd2live.algorithms.physics.PendulumAlgorithm").classLoader,
            )
            assertSame(
                io.github.psd2live.algorithms.physics.PhysicsGroups::class.java,
                physicsLoader.loadClass("io.github.psd2live.algorithms.physics.PhysicsGroups"),
            )
            val rigWithParams = syntheticWorkerRig().copy(
                parameters = listOf(
                    io.github.psd2live.format.model.Parameter("ParamAngleX", "Angle X", -30f, 30f, 0f),
                    io.github.psd2live.format.model.Parameter("ParamHairFront", "Hair Front", -1f, 1f, 0f),
                ),
            )
            val physicsConfig = io.github.psd2live.algorithms.physics.RigPhysicsEdit(
                id = "p1",
                name = "Hair",
                inputs = listOf(io.github.psd2live.algorithms.physics.PhysicsInput("ParamAngleX")),
                outputs = listOf(io.github.psd2live.algorithms.physics.PhysicsOutput("ParamHairFront")),
            ).toJson()
            val physicsOut = runtime.evaluate(
                physicsInstalled,
                physicsInstalled.manifest.algorithms.single(),
                rigWithParams,
                RigModifierInstance(
                    id = "phys-isolated-1",
                    type = physicsInstalled.manifest.algorithms.single().type,
                    version = 1,
                    targets = listOf(ModifierTarget("mesh", "m1")),
                    config = physicsConfig,
                    plugin = physicsInstalled.reference,
                ),
                {},
                store,
            )
            assertEquals(1, physicsOut.physics.groups.size)
            assertEquals("ParamHairFront", physicsOut.physics.groups.single().outputs.single().parameter)

            // Verify simulation plugin loads owned modifier helpers child-first without linkage errors.
            val simArtifact = artifacts.first { it.manifest.algorithms.any { a -> "simulation" in a.aliases } }
            val simLoader = assertNotNull(runtime.classLoaderFor(simArtifact.reference))
            val simInputClass = simLoader.loadClass("io.github.psd2live.core.modifier.SimulationInput")
            val simWeightsClass = simLoader.loadClass("io.github.psd2live.core.modifier.RigSimulationWeights")
            val simEditClass = simLoader.loadClass("io.github.psd2live.algorithms.simulation.RigSimEdit")
            assertSame(simLoader, simInputClass.classLoader)
            assertSame(simLoader, simWeightsClass.classLoader)
            assertSame(simLoader, simEditClass.classLoader)

            val rig = syntheticWorkerRig()
            val simConfig = buildJsonObject {
                put("id", "sim-loader-check")
                put("targets", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("m1"))))
            }
            val simEditCompanion = simEditClass.getField("Companion").get(null)
            val simEdit = simEditCompanion.javaClass
                .getMethod("fromJson", kotlinx.serialization.json.JsonObject::class.java)
                .invoke(simEditCompanion, simConfig)
            val simInputInstance = simInputClass.getField("INSTANCE").get(null)
            val simFingerprint = simInputClass
                .getMethod("simulationFingerprint", RigIR::class.java, simEditClass)
                .invoke(simInputInstance, rig, simEdit) as String
            assertEquals(
                true,
                simInputClass
                    .getMethod("simulationMatches", RigIR::class.java, simEditClass, String::class.java)
                    .invoke(simInputInstance, rig, simEdit, simFingerprint),
            )
            val simWeightsInstance = simWeightsClass.getField("INSTANCE").get(null)
            assertEquals(
                rig,
                simWeightsClass
                    .getMethod("apply", RigIR::class.java, kotlinx.serialization.json.JsonObject::class.java)
                    .invoke(simWeightsInstance, rig, simConfig),
            )
        } finally {
            runtime.close()
            prefs.removeNode()
            ModifierPluginStore.deleteTree(dir)
        }
    }
}
