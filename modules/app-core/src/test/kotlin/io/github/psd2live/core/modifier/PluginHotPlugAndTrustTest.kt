/**
 * Verifies in-process plugin JAR version isolation, Windows-safe shadow-copy hot-swap,
 * trust registry evaluation, Ed25519 overlays, embedded plugin gating, and embed policies.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.prefs.Preferences
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class PluginHotPlugAndTrustTest {
    private val json = Json { encodeDefaults = true }

    companion object {
        private val minimalPluginClasspath: String by lazy {
            val all = System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotBlank() }
            val filtered = all.filter { entry ->
                val lower = entry.lowercase()
                "algorithm-api" in lower || "format-model" in lower || "kotlin-stdlib" in lower ||
                    "kotlinx-serialization" in lower || lower.endsWith("classes\\kotlin\\main") ||
                    lower.endsWith("classes/kotlin/main")
            }
            (filtered.ifEmpty { all }).joinToString(File.pathSeparator)
        }

        private fun compileJarBytes(
            jarName: String,
            sources: Map<String, String>,
            extraClasspath: List<Path> = emptyList(),
            useHostClasspath: Boolean = true,
        ): ByteArray {
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) {
                "JDK compiler is required for PluginHotPlugAndTrustTest"
            }
            val buildDir = Files.createTempDirectory("hotplug-jar-cache-")
            try {
                val srcRoot = Files.createDirectories(buildDir.resolve("src"))
                val classesDir = Files.createDirectories(buildDir.resolve("classes"))
                val sourcePaths = sources.map { (relative, content) ->
                    val path = srcRoot.resolve(relative)
                    Files.createDirectories(path.parent)
                    Files.writeString(path, content)
                    path.toString()
                }
                val cpEntries = buildList {
                    if (useHostClasspath) add(minimalPluginClasspath)
                    extraClasspath.forEach { add(it.toString()) }
                }.filter { it.isNotBlank() }
                val errOut = java.io.ByteArrayOutputStream()
                val args = buildList {
                    if (cpEntries.isNotEmpty()) {
                        add("-cp")
                        add(cpEntries.joinToString(File.pathSeparator))
                    }
                    add("-d")
                    add(classesDir.toString())
                    addAll(sourcePaths)
                }
                val exitCode = compiler.run(null, null, errOut, *args.toTypedArray())
                assertEquals(0, exitCode, "javac failed for $jarName: ${errOut.toString(Charsets.UTF_8)}")
                val out = java.io.ByteArrayOutputStream()
                JarOutputStream(out).use { jar ->
                    Files.walk(classesDir).use { stream ->
                        stream.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                            val entryName = classesDir.relativize(file).toString().replace(File.separatorChar, '/')
                            jar.putNextEntry(JarEntry(entryName))
                            jar.write(Files.readAllBytes(file))
                            jar.closeEntry()
                        }
                    }
                }
                return out.toByteArray()
            } finally {
                ModifierPluginStore.deleteTree(buildDir)
            }
        }

        private val libJarCache = java.util.concurrent.ConcurrentHashMap<Pair<String, Float>, ByteArray>()

        private val depVersionClassTemplate: ByteArray by lazy {
            // Compile once with fixed-length 16-char UTF-8 placeholder "DEP_TAG_00000000" and float marker,
            // then instantiate distinct variants in microseconds by patching constant-pool UTF-8 / float bytes!
            val compiled = compileJarBytes(
                jarName = "template-dep.jar",
                useHostClasspath = false,
                sources = mapOf(
                    "com/thirdparty/dep/DepVersion.java" to """
                        package com.thirdparty.dep;

                        public final class DepVersion {
                            public static final String VERSION = "DEP_TAG_00000000".trim();
                            public static float opacity() {
                                return 0.1234567f;
                            }
                        }
                    """.trimIndent(),
                ),
            )
            java.util.jar.JarInputStream(compiled.inputStream()).use { jis ->
                var entry = jis.nextJarEntry
                while (entry != null) {
                    if (entry.name == "com/thirdparty/dep/DepVersion.class") return@use jis.readAllBytes()
                    entry = jis.nextJarEntry
                }
                error("Missing DepVersion.class")
            }
        }

        private fun replaceBytes(data: ByteArray, needle: ByteArray, replacement: ByteArray) {
            require(needle.size == replacement.size)
            outer@ for (i in 0..data.size - needle.size) {
                for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
                replacement.copyInto(data, i)
                return
            }
            error("Pattern not found in class template")
        }

        private fun cachedLibJar(tag: String, opacity: Float): ByteArray =
            libJarCache.computeIfAbsent(tag to opacity) {
                require(tag.length <= 16)
                val patched = depVersionClassTemplate.copyOf()
                val paddedTag = tag.padEnd(16, ' ')
                replaceBytes(patched, "DEP_TAG_00000000".toByteArray(Charsets.UTF_8), paddedTag.toByteArray(Charsets.UTF_8))
                val oldBits = java.nio.ByteBuffer.allocate(4).putFloat(0.1234567f).array()
                val newBits = java.nio.ByteBuffer.allocate(4).putFloat(opacity).array()
                replaceBytes(patched, oldBits, newBits)
                val out = java.io.ByteArrayOutputStream()
                JarOutputStream(out).use { jar ->
                    jar.putNextEntry(JarEntry("com/thirdparty/dep/DepVersion.class").apply { time = 0L })
                    jar.write(patched)
                    jar.closeEntry()
                }
                out.toByteArray()
            }

        // Single universal plugin.jar compiled once and reused across all plugin IDs/algorithm types!
        private val sharedPluginJarBytes: ByteArray by lazy {
            val stubLibDir = Files.createTempDirectory("hotplug-stub-lib-")
            try {
                val stubLib = stubLibDir.resolve("shared-dep.jar")
                Files.write(stubLib, cachedLibJar("stub", 0.5f))
                compileJarBytes(
                    jarName = "plugin.jar",
                    extraClasspath = listOf(stubLib),
                    sources = mapOf(
                        "com/example/hotplug/LibUsingModule.java" to """
                            package com.example.hotplug;

                            import com.thirdparty.dep.DepVersion;
                            import io.github.psd2live.core.modifier.*;
                            import io.github.psd2live.format.model.Mesh;
                            import io.github.psd2live.format.model.RigIR;
                            import kotlin.Unit;
                            import kotlin.jvm.functions.Function0;
                            import java.util.Collections;

                            public final class LibUsingModule implements InProcessModifierModule {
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
                                                before.getName() + ":" + DepVersion.VERSION,
                                                before.getParent(),
                                                before.getBlend(),
                                                before.getAlphaBlend(),
                                                before.getMaskedBy(),
                                                before.getInvertMask(),
                                                before.getGeometry(),
                                                before.getOffsets(),
                                                before.getChannels(),
                                                before.getDrawOrder(),
                                                DepVersion.opacity(),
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
                    ),
                )
            } finally {
                ModifierPluginStore.deleteTree(stubLibDir)
            }
        }
    }

    private fun buildPluginWithLibZip(
        workDir: Path,
        pluginId: String,
        version: String,
        algorithmType: String,
        libVersionTag: String,
        opacityValue: Float,
        libRelPath: String = "libs/shared-dep.jar",
        embedPolicy: String = PluginEmbedPolicy.AUTO,
        externalArtifacts: List<ExternalArtifactRef> = emptyList(),
    ): Path {
        val pluginJarBytes = sharedPluginJarBytes
        val libJarBytes = cachedLibJar(libVersionTag, opacityValue)
        val manifest = ModifierPluginManifest(
            protocol = 1,
            id = pluginId,
            version = version,
            name = "Lib Plugin $pluginId@$version",
            runtimeMode = InProcessPluginRuntime.RUNTIME_MODE,
            entrypointClass = "com.example.hotplug.LibUsingModule",
            commands = emptyMap(),
            files = mapOf(
                "plugin.jar" to ModifierPluginStore.hash(pluginJarBytes),
                libRelPath to ModifierPluginStore.hash(libJarBytes),
            ),
            algorithms = listOf(
                ModifierPluginAlgorithm(
                    type = algorithmType,
                    version = 1,
                    name = "Lib Op",
                    targets = setOf("mesh"),
                    reads = setOf("mesh"),
                    writes = setOf("mesh"),
                    configSchema = buildJsonObject { put("type", "object") },
                    defaults = buildJsonObject {},
                ),
            ),
            embedPolicy = embedPolicy,
            libs = listOf(libRelPath),
            externalArtifacts = externalArtifacts,
        )
        val manifestBytes = json.encodeToString(ModifierPluginManifest.serializer(), manifest).encodeToByteArray()

        val zipPath = workDir.resolve("${pluginId.replace('.', '_')}-$version.p2lplugin")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("plugin.jar"))
            zip.write(pluginJarBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(libRelPath))
            zip.write(libJarBytes)
            zip.closeEntry()
        }
        return zipPath
    }

    @Test
    fun libsJarVersionIsolationBetweenTwoInProcessPlugins() {
        val dir = Files.createTempDirectory("plugin-libs-iso-")
        val prefs = Preferences.userRoot().node("plugin-libs-iso/" + UUID.randomUUID())
        val shadowBase = dir.resolve("shadows")
        val runtime = InProcessPluginRuntime(maxLoadedPlugins = 8, shadowBaseDir = shadowBase)
        val store = ModifierPluginStore(dir.resolve("installed"), prefs, inProcessRuntime = runtime)
        try {
            val zipA = buildPluginWithLibZip(dir, "thirdparty.alpha", "1.0.0", "thirdparty.alpha/op", "dep-1.0", 0.3f)
            val zipB = buildPluginWithLibZip(dir, "thirdparty.beta", "1.0.0", "thirdparty.beta/op", "dep-2.0", 0.8f)

            val pkgA = store.install(zipA.toString())
            val pkgB = store.install(zipB.toString())

            val rig = syntheticWorkerRig()
            val instA = RigModifierInstance("a1", "thirdparty.alpha/op", 1, listOf(ModifierTarget("mesh", "m1")), plugin = pkgA.reference)
            val instB = RigModifierInstance("b1", "thirdparty.beta/op", 1, listOf(ModifierTarget("mesh", "m1")), plugin = pkgB.reference)

            val outA = runtime.evaluate(pkgA, pkgA.manifest.algorithms.single(), rig, instA, {}, store)
            val outB = runtime.evaluate(pkgB, pkgB.manifest.algorithms.single(), rig, instB, {}, store)

            assertEquals("m1:dep-1.0", outA.meshes.single().name)
            assertEquals(0.3f, outA.meshes.single().opacity)
            assertEquals("m1:dep-2.0", outB.meshes.single().name)
            assertEquals(0.8f, outB.meshes.single().opacity)

            val loaderA = assertNotNull(runtime.classLoaderFor(pkgA.reference))
            val loaderB = assertNotNull(runtime.classLoaderFor(pkgB.reference))
            assertNotSame(loaderA, loaderB)

            val depClassA = loaderA.loadClass("com.thirdparty.dep.DepVersion")
            val depClassB = loaderB.loadClass("com.thirdparty.dep.DepVersion")
            assertSame(loaderA, depClassA.classLoader)
            assertSame(loaderB, depClassB.classLoader)
            assertNotSame(depClassA, depClassB)
            assertEquals("dep-1.0", depClassA.getField("VERSION").get(null))
            assertEquals("dep-2.0", depClassB.getField("VERSION").get(null))

            // Frozen host ABI classes remain shared parent-first.
            assertSame(RigIR::class.java, loaderA.loadClass(RigIR::class.java.name))
            assertSame(InProcessModifierModule::class.java, loaderB.loadClass(InProcessModifierModule::class.java.name))
        } finally {
            runtime.close()
            prefs.removeNode()
            ModifierPluginStore.deleteTree(dir)
        }
    }

    @Test
    fun windowsSafeShadowCopyHotSwapAndCleanup() {
        val dir = Files.createTempDirectory("plugin-shadow-hotswap-")
        val prefs = Preferences.userRoot().node("plugin-shadow-hotswap/" + UUID.randomUUID())
        val shadowBase = dir.resolve("shadows")
        val runtime = InProcessPluginRuntime(maxLoadedPlugins = 8, shadowBaseDir = shadowBase)
        val store = ModifierPluginStore(dir.resolve("installed"), prefs, inProcessRuntime = runtime)
        try {
            val zipV1 = buildPluginWithLibZip(dir, "thirdparty.hotswap", "1.0.0", "thirdparty.hotswap/op", "v1", 0.2f)
            val zipV2 = buildPluginWithLibZip(dir, "thirdparty.hotswap", "2.0.0", "thirdparty.hotswap/op", "v2", 0.9f)

            val rev0 = store.revision.value
            val pkgV1 = store.install(zipV1.toString())
            assertTrue(store.revision.value > rev0)

            val rig = syntheticWorkerRig()
            val instV1 = RigModifierInstance("h1", "thirdparty.hotswap/op", 1, listOf(ModifierTarget("mesh", "m1")), plugin = pkgV1.reference)
            val out1 = runtime.evaluate(pkgV1, pkgV1.manifest.algorithms.single(), rig, instV1, {}, store)
            assertEquals("m1:v1", out1.meshes.single().name)
            assertEquals(0.2f, out1.meshes.single().opacity)

            val loaderV1 = assertNotNull(runtime.classLoaderFor(pkgV1.reference))
            val shadowDirV1 = assertNotNull(runtime.shadowDirectoryFor(pkgV1.reference))
            assertTrue(Files.isDirectory(shadowDirV1))
            assertTrue(Files.isRegularFile(shadowDirV1.resolve("pkg/plugin.jar")))
            assertTrue(Files.isRegularFile(shadowDirV1.resolve("pkg/libs/shared-dep.jar")))

            // While pkgV1 is STILL LOADED in memory, overwrite AND delete the original JARs on disk.
            // Because PluginClassLoader only opens shadow-copied JARs, Windows never file-locks the originals.
            val origJar = pkgV1.directory.resolve("plugin.jar")
            val origLib = pkgV1.directory.resolve("libs/shared-dep.jar")
            val originalBytes = Files.readAllBytes(origJar)
            Files.write(origJar, originalBytes)
            Files.delete(origJar)
            assertFalse(Files.exists(origJar))
            Files.delete(origLib)
            assertFalse(Files.exists(origLib))

            // Restore original JARs briefly only if needed? No - let's install v2 and hot-reload directly!
            val pkgV2 = store.install(zipV2.toString())
            assertTrue(runtime.hotReload(pkgV2, store))

            // Old v1 classloader is closed and its shadow directory is cleaned up!
            assertTrue(loaderV1.isClosed)
            assertFalse(Files.exists(shadowDirV1), "Old shadow directory should be deleted on hot-reload")
            assertNull(runtime.classLoaderFor(pkgV1.reference))

            val loaderV2 = assertNotNull(runtime.classLoaderFor(pkgV2.reference))
            val shadowDirV2 = assertNotNull(runtime.shadowDirectoryFor(pkgV2.reference))
            assertNotSame(loaderV1, loaderV2)
            assertTrue(Files.isDirectory(shadowDirV2))

            val instV2 = RigModifierInstance("h1", "thirdparty.hotswap/op", 1, listOf(ModifierTarget("mesh", "m1")), plugin = pkgV2.reference)
            val out2 = runtime.evaluate(pkgV2, pkgV2.manifest.algorithms.single(), rig, instV2, {}, store)
            assertEquals("m1:v2", out2.meshes.single().name)
            assertEquals(0.9f, out2.meshes.single().opacity)

            // Dev-reload hook evicts classloader, cleans shadow dir, and bumps store revision.
            val revBeforeDevReload = store.revision.value
            store.notifyDevReload("thirdparty.hotswap", pkgV2.reference)
            assertTrue(store.revision.value > revBeforeDevReload)
            assertTrue(loaderV2.isClosed)
            assertFalse(Files.exists(shadowDirV2), "Shadow directory should be deleted after notifyDevReload")
            assertNull(runtime.classLoaderFor(pkgV2.reference))
        } finally {
            runtime.close()
            prefs.removeNode()
            ModifierPluginStore.deleteTree(dir)
        }
    }

    @Test
    fun trustRegistryEvaluatesOfficialCommunityUserDevAndEd25519Overlay() {
        val dir = Files.createTempDirectory("plugin-trust-test-")
        try {
            val trustStoreFile = dir.resolve("trusted-plugins.json")
            val officialSha = "a".repeat(64)
            val communitySha = "b".repeat(64)
            val unknownSha = "c".repeat(64)
            val overlaySha = "d".repeat(64)

            // Bundled resource loads cleanly offline.
            assertNotNull(PluginTrustRegistry.loadBundledVerifiedEntries())

            val registry = PluginTrustRegistry(
                userTrustStorePath = trustStoreFile,
                bundledEntries = listOf(
                    VerifiedPluginEntry("official.demo", "1.0.0", officialSha, "psd2live", VerifiedPluginEntry.TIER_OFFICIAL),
                    VerifiedPluginEntry("community.demo", "1.2.0", communitySha, "alice", VerifiedPluginEntry.TIER_COMMUNITY),
                ),
            )

            // Official and community verified entries auto-allow both locally and for export.
            val officialStatus = registry.evaluateTrust("official.demo", "1.0.0", officialSha)
            assertEquals(PluginTrustStatus.VERIFIED_OFFICIAL, officialStatus)
            assertTrue(officialStatus.allowsExecution)
            assertTrue(officialStatus.isVerifiedForExport)

            val communityStatus = registry.evaluateTrust("community.demo", "1.2.0", communitySha)
            assertEquals(PluginTrustStatus.VERIFIED_COMMUNITY, communityStatus)
            assertTrue(communityStatus.allowsExecution)
            assertTrue(communityStatus.isVerifiedForExport)

            // Built-in bundled official plugins automatically resolve as VERIFIED_OFFICIAL.
            val builtinPhysics = assertNotNull(BundledAlgorithmArtifacts.find("physics", 1))
            assertEquals(
                PluginTrustStatus.VERIFIED_OFFICIAL,
                registry.evaluateTrust(builtinPhysics.reference.id, builtinPhysics.reference.version, builtinPhysics.reference.digest),
            )

            // Unknown plugin is UNTRUSTED until user trusts by sha256.
            assertEquals(PluginTrustStatus.UNTRUSTED, registry.evaluateTrust("thirdparty.unknown", "1.0.0", unknownSha))
            assertFalse(PluginTrustStatus.UNTRUSTED.allowsExecution)

            // Dev Mode local-directory trust grants DEV_LOCAL locally, but UNTRUSTED when exported!
            val devStatus = registry.evaluateTrust("dev.local", "0.1.0", unknownSha, isDevLocal = true)
            assertEquals(PluginTrustStatus.DEV_LOCAL, devStatus)
            assertTrue(devStatus.allowsExecution)
            assertFalse(devStatus.isVerifiedForExport)
            assertEquals(PluginTrustStatus.UNTRUSTED, registry.evaluateExportTrust("dev.local", "0.1.0", unknownSha))

            // User trusts unknownSha -> persists to disk and survives reload in a fresh registry instance.
            registry.trustBySha256(unknownSha, "thirdparty.unknown", "1.0.0")
            assertEquals(PluginTrustStatus.USER_TRUSTED, registry.evaluateTrust("thirdparty.unknown", "1.0.0", unknownSha))
            assertEquals(PluginTrustStatus.UNTRUSTED, registry.evaluateExportTrust("thirdparty.unknown", "1.0.0", unknownSha))

            val reloadedRegistry = PluginTrustRegistry(userTrustStorePath = trustStoreFile, bundledEntries = emptyList())
            assertEquals(PluginTrustStatus.USER_TRUSTED, reloadedRegistry.evaluateTrust("thirdparty.unknown", "1.0.0", unknownSha))

            // Ed25519 signed incremental overlay: valid signature succeeds, tampered payload is rejected.
            val keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val overlayPayload = json.encodeToString(
                VerifiedPluginManifest.serializer(),
                VerifiedPluginManifest(
                    schemaVersion = 1,
                    entries = listOf(
                        VerifiedPluginEntry("community.overlay", "2.0.0", overlaySha, "bob", VerifiedPluginEntry.TIER_COMMUNITY),
                    ),
                ),
            )
            val signer = Signature.getInstance("Ed25519")
            signer.initSign(keyPair.private)
            signer.update(overlayPayload.toByteArray(Charsets.UTF_8))
            val validSigBase64 = Base64.getEncoder().encodeToString(signer.sign())

            val tamperedOverlay = SignedVerifiedPluginOverlay(
                payloadJson = overlayPayload.replace("community.overlay", "evil.tampered"),
                signatureBase64 = validSigBase64,
            )
            assertFalse(registry.applySignedOverlay(tamperedOverlay, keyPair.public))
            assertEquals(PluginTrustStatus.UNTRUSTED, registry.evaluateTrust("evil.tampered", "2.0.0", overlaySha))

            val validOverlay = SignedVerifiedPluginOverlay(
                payloadJson = overlayPayload,
                signatureBase64 = validSigBase64,
            )
            assertTrue(registry.applySignedOverlay(validOverlay, keyPair.public))
            assertEquals(PluginTrustStatus.VERIFIED_COMMUNITY, registry.evaluateTrust("community.overlay", "2.0.0", overlaySha))
        } finally {
            ModifierPluginStore.deleteTree(dir)
        }
    }

    @Test
    fun embeddedPluginResolutionIsTrustGatedUntilUserTrustsSha256() {
        val dir = Files.createTempDirectory("plugin-embedded-trust-")
        val prefs = Preferences.userRoot().node("plugin-embedded-trust/" + UUID.randomUUID())
        val shadowBase = dir.resolve("shadows")
        val runtime = InProcessPluginRuntime(maxLoadedPlugins = 8, shadowBaseDir = shadowBase)
        val trustRegistry = PluginTrustRegistry(
            userTrustStorePath = dir.resolve("trusted-plugins.json"),
            bundledEntries = emptyList(),
        )
        val store = ModifierPluginStore(
            root = dir.resolve("installed"),
            preferences = prefs,
            trustRegistry = trustRegistry,
            inProcessRuntime = runtime,
        )
        try {
            val zipPath = buildPluginWithLibZip(dir, "embedded.custom", "1.0.0", "embedded.custom/op", "emb-1", 0.6f)
            val inspected = store.inspect(zipPath.toString())
            val ref = inspected.reference

            val provider = object : EmbeddedPluginProvider {
                override fun hasEmbeddedPlugin(sha256: String): Boolean = sha256.equals(ref.digest, ignoreCase = true)
                override fun extractEmbeddedPlugin(sha256: String, target: Path): Boolean {
                    if (!hasEmbeddedPlugin(sha256)) return false
                    Files.copy(zipPath, target)
                    return true
                }
            }
            store.registerProjectEmbeddedProvider("proj-1", provider)

            // Untrusted embedded plugin is materialized-only, NOT runnable, and never loaded!
            val untrustedRes = assertNotNull(ModifierPluginCatalog.embeddedStatus(ref, store))
            assertEquals(PluginTrustStatus.UNTRUSTED, untrustedRes.trustStatus)
            assertFalse(untrustedRes.isRunnable)
            assertNull(untrustedRes.entry)
            assertNotNull(untrustedRes.materializedDirectory)
            assertNull(store.findRunnable(ref))
            assertFalse(ModifierPluginCatalog.available("embedded.custom/op", 1, ref, store))
            assertNull(runtime.classLoaderFor(ref))

            // User trusts the exact SHA-256 -> becomes runnable and evaluates cleanly in-process!
            val revBefore = store.revision.value
            store.trustEmbeddedPlugin(ref.digest, ref.id, ref.version)
            assertTrue(store.revision.value > revBefore)

            val trustedRes = assertNotNull(ModifierPluginCatalog.embeddedStatus(ref, store))
            assertEquals(PluginTrustStatus.USER_TRUSTED, trustedRes.trustStatus)
            assertTrue(trustedRes.isRunnable)
            val entry = assertNotNull(trustedRes.entry)
            assertTrue(ModifierPluginCatalog.available("embedded.custom/op", 1, ref, store))

            val rig = syntheticWorkerRig()
            val instance = RigModifierInstance("e1", "embedded.custom/op", 1, listOf(ModifierTarget("mesh", "m1")), plugin = ref)
            val output = runtime.evaluate(entry, entry.manifest.algorithms.single(), rig, instance, {}, store)
            assertEquals("m1:emb-1", output.meshes.single().name)
            assertEquals(0.6f, output.meshes.single().opacity)
            assertNotNull(runtime.classLoaderFor(ref))

            // Revoking trust evicts the classloader and blocks execution again.
            assertTrue(store.revokeEmbeddedPluginTrust(ref.digest))
            assertNull(runtime.classLoaderFor(ref))
            assertNull(store.findRunnable(ref))
            assertFalse(ModifierPluginCatalog.available("embedded.custom/op", 1, ref, store))
        } finally {
            runtime.close()
            prefs.removeNode()
            ModifierPluginStore.deleteTree(dir)
        }
    }

    @Test
    fun embedPolicyAndExternalArtifactsManifestBehaviorAndValidation() {
        val modelRef = ExternalArtifactRef(
            artifactId = "sam2-hiera-large",
            sha256 = "e".repeat(64),
            sourceRef = "https://example.invalid/models/sam2-hiera-large.onnx",
            sizeBytes = 890_000_000L,
            kind = "onnx-model",
        )
        val algo = ModifierPluginAlgorithm(
            type = "heavy.ai/segment",
            version = 1,
            name = "Heavy AI Segment",
            configSchema = buildJsonObject { put("type", "object") },
            defaults = buildJsonObject {},
        )

        // Default auto policy: <= 10 MB embeds, > 10 MB does not.
        val autoManifest = ModifierPluginManifest(
            id = "heavy.ai",
            version = "1.0.0",
            name = "Auto Plugin",
            files = mapOf("plugin.jar" to "1".repeat(64)),
            algorithms = listOf(algo),
        )
        assertEquals(PluginEmbedPolicy.AUTO, autoManifest.embedPolicy)
        assertTrue(autoManifest.shouldEmbedInProject(PluginEmbedPolicy.DEFAULT_MAX_AUTO_EMBED_BYTES))
        assertFalse(autoManifest.shouldEmbedInProject(PluginEmbedPolicy.DEFAULT_MAX_AUTO_EMBED_BYTES + 1L))

        // Explicit embed policy always returns true.
        val embedManifest = autoManifest.copy(embedPolicy = PluginEmbedPolicy.EMBED)
        assertTrue(embedManifest.shouldEmbedInProject(PluginEmbedPolicy.DEFAULT_MAX_AUTO_EMBED_BYTES + 1L))

        // External-only policy with externalArtifacts NEVER embeds regardless of package size.
        val externalOnlyManifest = autoManifest.copy(
            embedPolicy = PluginEmbedPolicy.EXTERNAL_ONLY,
            externalArtifacts = listOf(modelRef),
        )
        assertFalse(externalOnlyManifest.shouldEmbedInProject(1024L))
        val encoded = json.encodeToString(ModifierPluginManifest.serializer(), externalOnlyManifest)
        val decoded = json.decodeFromString(ModifierPluginManifest.serializer(), encoded)
        assertEquals(PluginEmbedPolicy.EXTERNAL_ONLY, decoded.embedPolicy)
        assertEquals(listOf(modelRef), decoded.externalArtifacts)

        // Backward compatibility: legacy manifest JSON omitting embedPolicy, libs, externalArtifacts.
        val legacyJson = """
            {
              "protocol": 1,
              "id": "legacy.pkg",
              "version": "1.0.0",
              "name": "Legacy",
              "commands": {"jvm": ["${'$'}JAVA", "-jar", "worker.jar"]},
              "files": {"worker.jar": "${"2".repeat(64)}"},
              "algorithms": [{
                "type": "legacy.pkg/op",
                "version": 1,
                "name": "Legacy Op",
                "configSchema": {"type": "object"},
                "defaults": {}
              }]
            }
        """.trimIndent()
        val legacyDecoded = Json.decodeFromString(ModifierPluginManifest.serializer(), legacyJson)
        assertEquals(PluginEmbedPolicy.AUTO, legacyDecoded.embedPolicy)
        assertEquals(emptyList(), legacyDecoded.libs)
        assertEquals(emptyList(), legacyDecoded.externalArtifacts)

        // Store validation rejects invalid embedPolicy and unlisted libs.
        val dir = Files.createTempDirectory("plugin-manifest-val-")
        try {
            val jarBytes = "dummy-jar".encodeToByteArray()
            val jarHash = ModifierPluginStore.hash(jarBytes)
            Files.write(dir.resolve("plugin.jar"), jarBytes)

            val badPolicy = autoManifest.copy(
                runtimeMode = InProcessPluginRuntime.RUNTIME_MODE,
                entrypointClass = "com.example.Mod",
                files = mapOf("plugin.jar" to jarHash),
                embedPolicy = "invalid-policy",
            )
            Files.writeString(dir.resolve("plugin.json"), json.encodeToString(ModifierPluginManifest.serializer(), badPolicy))
            assertFailsWith<IllegalArgumentException> {
                ModifierPluginStore.inspectPackageDirectory(dir)
            }

            val unlistedLib = badPolicy.copy(
                embedPolicy = PluginEmbedPolicy.EXTERNAL_ONLY,
                libs = listOf("libs/missing.jar"),
            )
            Files.writeString(dir.resolve("plugin.json"), json.encodeToString(ModifierPluginManifest.serializer(), unlistedLib))
            assertFailsWith<IllegalArgumentException> {
                ModifierPluginStore.inspectPackageDirectory(dir)
            }
        } finally {
            ModifierPluginStore.deleteTree(dir)
        }
    }
}
