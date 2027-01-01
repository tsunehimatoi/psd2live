/**
 * Verifies plugin dev SDK discovery, host capability contracts, scaffolding, source store,
 * managed builds, Python entrypoint resolution, and compiler diagnostics parsing.
 */
package io.github.psd2live.core.modifier

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

@org.junit.jupiter.api.Tag("integration")
class PluginDevScaffoldAndBuildTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `SDK discovery follows manifest dependencies with encoded names and cycles`() {
        fun jar(name: String, classpath: String): Path = tempDir.resolve(name).also { path ->
            val manifest = Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                mainAttributes[Attributes.Name.CLASS_PATH] = classpath
            }
            JarOutputStream(Files.newOutputStream(path), manifest).use { }
        }
        val compile = jar("format-compile with spaces.jar", "wrapper.jar")
        val wrapper = jar("wrapper.jar", "format-compile%20with%20spaces.jar https://invalid.example/remote.jar")
        val ordinary = jar("algorithm-api.jar", "")
        val classpath = listOf(wrapper, ordinary, compile).joinToString(java.io.File.pathSeparator)
        assertEquals(listOf(wrapper, compile, ordinary), PluginDevContracts.classpathEntries(classpath))
    }

    @Test
    fun `contracts describe host capabilities and stage SDK jars`() {
        val sdkDir = tempDir.resolve("sdk")
        PluginDevContracts.stageSdkDirectory(sdkDir)
        val env = PluginDevContracts.environmentCheck(sdkDir = sdkDir, stageSdkIfMissing = false)
        assertTrue(env.jdkOk, "Expected JDK 25+, got ${env.jdkVersion}")
        assertTrue(env.sdkReady, "Expected staged SDK jars in $sdkDir, missing=${env.missing}")
        assertTrue(env.sdkJars.any { it.contains("algorithm-api") })
        assertTrue(env.sdkJars.any { it.contains("algorithm-worker") })
        assertTrue(env.sdkJars.any { it.contains("format-model") })
        assertTrue(env.sdkJars.any { it.contains("format-eval") })

        val contract = PluginDevContracts.describe(includeExample = true, sdkDir = sdkDir)
        assertEquals(PluginDevContracts.HOST_API_VERSION, contract["host_api_version"]?.jsonPrimitive?.content)
        assertTrue(contract["targets"]!!.jsonArray.any { it.jsonPrimitive.content == "mesh" })
        assertTrue(contract["config_schema_keywords"]!!.jsonArray.any { it.jsonPrimitive.content == "minimum" })
        assertNotNull(contract["minimal_example"]?.jsonObject?.get("worker_source"))
    }

    @Test
    fun `describe auto-stages SDK on fresh directory without false env_sdk_missing`() {
        val freshSdkDir = tempDir.resolve("fresh-sdk")
        assertFalse(Files.exists(freshSdkDir))

        val contract = PluginDevContracts.describe(includeExample = false, sdkDir = freshSdkDir)
        val env = contract["environment"]!!.jsonObject
        assertTrue(env["sdk_ready"]!!.jsonPrimitive.boolean, "Expected describe() to stage SDK into $freshSdkDir, env=$env")
        val sdkJars = env["sdk_jars"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(sdkJars.any { it.contains("algorithm-api") })
        assertTrue(sdkJars.any { it.contains("algorithm-worker") })
        assertTrue(sdkJars.any { it.contains("format-model") })
        assertTrue(sdkJars.any { it.contains("format-eval") })
        val missing = env["missing"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertFalse("psd2live_sdk" in missing)
        val diagnosticCodes = env["diagnostics"]!!.jsonArray.map { it.jsonObject["code"]!!.jsonPrimitive.content }
        assertFalse("env_sdk_missing" in diagnosticCodes)
    }

    @Test
    fun `gradle child process inherits host JAVA_HOME and TLS truststore properties`() {
        val baseCmd = listOf("gradlew", "pluginPackage", "--no-daemon")
        val hostProps = mapOf(
            "javax.net.ssl.trustStore" to "/etc/ssl/corp certs/cacerts",
            "javax.net.ssl.trustStoreType" to "PKCS12",
            "javax.net.ssl.trustStorePassword" to "changeit",
            "javax.net.ssl.trustStoreProvider" to "SUN",
        )
        val (effectiveCmd, envOverrides) = PluginDevBuilder.buildGradleProcessLaunch(
            command = baseCmd,
            hostJavaHome = "/opt/jdk-25",
            hostSystemProperty = { hostProps[it] },
            existingEnv = mapOf("GRADLE_OPTS" to "-Xmx512m"),
        )

        assertEquals("/opt/jdk-25", envOverrides["JAVA_HOME"])
        val gradleOpts = envOverrides["GRADLE_OPTS"] ?: ""
        assertTrue(gradleOpts.startsWith("-Xmx512m "), "Expected existing GRADLE_OPTS preserved: $gradleOpts")
        assertTrue(gradleOpts.contains("\"-Djavax.net.ssl.trustStore=/etc/ssl/corp certs/cacerts\""), gradleOpts)
        assertTrue(gradleOpts.contains("-Djavax.net.ssl.trustStoreType=PKCS12"), gradleOpts)
        assertTrue(gradleOpts.contains("-Djavax.net.ssl.trustStorePassword=changeit"), gradleOpts)
        assertTrue(gradleOpts.contains("-Djavax.net.ssl.trustStoreProvider=SUN"), gradleOpts)

        assertTrue("-Djavax.net.ssl.trustStore=/etc/ssl/corp certs/cacerts" in effectiveCmd)
        assertTrue("-Djavax.net.ssl.trustStoreType=PKCS12" in effectiveCmd)
        assertFalse(effectiveCmd.any { it.startsWith("-Djavax.net.ssl.trustStorePassword=") }, "Truststore password must not appear on argv")
        assertTrue("-Djavax.net.ssl.trustStoreProvider=SUN" in effectiveCmd)
    }

    @Test
    fun `runtime file copy preserves executable bit`() {
        val src = tempDir.resolve("src-worker")
        Files.writeString(src, "#!/usr/bin/env python3\nprint('ok')\n")
        src.toFile().setExecutable(true, true)

        val dst = tempDir.resolve("runtime").resolve("bin").resolve("worker")
        ModifierPluginWorkers.copyRuntimeFile(src, dst)

        assertTrue(Files.isRegularFile(dst))
        if (Files.isExecutable(src)) {
            assertTrue(Files.isExecutable(dst), "Expected copied runtime file to preserve executable bit")
        }
    }

    @Test
    fun `python interpreter token is validated and resolved across platforms`() {
        val pkgDir = tempDir.resolve("py-plugin").also { Files.createDirectories(it) }
        val workerPy = pkgDir.resolve("worker.py")
        val sdkPy = pkgDir.resolve("psd2live_plugin.py")
        Files.writeString(workerPy, "import psd2live_plugin\n")
        Files.writeString(sdkPy, "# sdk\n")

        val filesMap = mapOf(
            "worker.py" to ModifierPluginStore.hash(workerPy),
            "psd2live_plugin.py" to ModifierPluginStore.hash(sdkPy),
        )
        val manifest = ModifierPluginManifest(
            protocol = 2,
            id = "custom.pyfx",
            version = "1.0.0",
            name = "Python FX",
            commands = mapOf("python" to listOf("\$PYTHON", "-u", "worker.py")),
            files = filesMap,
            algorithms = listOf(
                ModifierPluginAlgorithm(
                    type = "custom.pyfx/op",
                    version = 1,
                    name = "Py Op",
                    category = "plugins",
                    targets = setOf("mesh"),
                    reads = setOf("mesh"),
                    writes = setOf("mesh"),
                    composableKinds = setOf("mesh"),
                    configSchema = kotlinx.serialization.json.buildJsonObject { },
                    defaults = kotlinx.serialization.json.buildJsonObject { },
                )
            ),
        )
        val codec = kotlinx.serialization.json.Json { encodeDefaults = true }
        Files.writeString(pkgDir.resolve("plugin.json"), codec.encodeToString(ModifierPluginManifest.serializer(), manifest))

        val installed = ModifierPluginStore.inspectPackageDirectory(pkgDir)
        assertEquals("custom.pyfx", installed.manifest.id)
        val validated = PluginDevBuilder.validateStagedPackage(pkgDir)
        assertEquals("custom.pyfx", validated.id)

        val runtimeDir = tempDir.resolve("py-runtime")
        val launch = ModifierPluginWorkers.launchCommand(
            entry = installed,
            runtimeDir = runtimeDir,
            targetPlatform = "linux-x86_64",
            pythonExecutable = { "/usr/bin/python3" },
        )
        assertEquals(listOf("/usr/bin/python3", "-u", runtimeDir.resolve("worker.py").toString()), launch)

        // Reject inline code execution or unpackaged script paths
        assertThrows(IllegalArgumentException::class.java) {
            ModifierPluginStore.validateCommandEntrypoint(listOf("\$PYTHON", "-c", "print(1)"), filesMap)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModifierPluginStore.validateCommandEntrypoint(listOf("\$PYTHON", "missing.py"), filesMap)
        }

        // Verify explicit override resolution
        assertEquals(
            "/custom/venv/bin/python",
            ModifierPluginWorkers.resolvePythonExecutable(targetPlatform = "linux-x86_64", explicitBin = "/custom/venv/bin/python"),
        )
    }

    @Test
    fun `scaffold creates standalone project and refuses overwrite`() {
        val projectDir = tempDir.resolve("my-plugin")
        PluginDevScaffold.scaffold(
            PluginDevScaffoldRequest(
                targetDir = projectDir,
                pluginId = "custom.opacity_fx",
                name = "Opacity FX",
                algorithmType = "custom.opacity_fx/scale",
                algorithmName = "Scale Opacity",
                baseVersion = "0.1.0",
                targets = setOf("mesh"),
            )
        )
        assertTrue(Files.isRegularFile(projectDir.resolve("settings.gradle.kts")))
        assertTrue(Files.isRegularFile(projectDir.resolve("build.gradle.kts")))
        assertTrue(Files.isRegularFile(projectDir.resolve("plugin-meta.json")))
        assertTrue(Files.isRegularFile(projectDir.resolve("src/main/kotlin/custom/opacity_fx/PluginWorker.kt")))

        assertThrows(IllegalArgumentException::class.java) {
            PluginDevScaffold.scaffold(
                PluginDevScaffoldRequest(
                    targetDir = projectDir,
                    pluginId = "custom.opacity_fx",
                    name = "Opacity FX",
                )
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PluginDevScaffold.scaffold(
                PluginDevScaffoldRequest(
                    targetDir = tempDir.resolve("bad-builtin"),
                    pluginId = "builtin.fake",
                    name = "Fake",
                )
            )
        }
    }

    @Test
    fun `source store registers lists updates and detaches`() {
        val storeFile = tempDir.resolve("dev-sources.json")
        val store = PluginDevSourceStore(storeFile)
        val projectDir = tempDir.resolve("src-proj").also { Files.createDirectories(it) }

        val source = store.register(projectDir, PluginDevSourceMode.MANAGED_BUILD)
        assertEquals(PluginDevContracts.CUSTOM_PLUGIN_PROFILE, source.profileId)
        assertEquals(1, store.list().size)

        val updated = store.updatePackageIds(source.sourceId, listOf("custom.demo"), status = "built")
        assertEquals(listOf("custom.demo"), updated.packageIds)
        assertEquals("built", updated.status)

        assertTrue(store.detach(source.sourceId))
        assertTrue(store.list().isEmpty())

        val missingEx = assertThrows(PluginDevException::class.java) {
            store.register(tempDir.resolve("does-not-exist"), PluginDevSourceMode.MANAGED_BUILD)
        }
        assertEquals("dev_source_missing", missingEx.code)
    }

    @Test
    fun `builder builds prebuilt package zip with +dev buildId and detects unchanged`() {
        val zipPath = createSyntheticPluginZip(
            workDir = tempDir,
            id = "custom.prebuilt",
            algorithmType = "custom.prebuilt/op",
            algorithmVersion = 1,
            protocol = 2,
        )
        val store = PluginDevSourceStore(tempDir.resolve("dev-sources.json"))
        val source = store.register(zipPath, PluginDevSourceMode.BUILT_PACKAGE)

        val artifacts = PluginDevArtifactStore.Store(tempDir.resolve("artifacts"))

        val first = PluginDevBuilder.build(
            sourceId = source.sourceId,
            sourceStore = store,
            sealArtifact = artifacts::seal,
            listArtifacts = artifacts::list,
        )
        assertFalse(first.unchanged)
        assertTrue(first.artifact.manifest.version.startsWith("1.0.0+dev."))
        assertEquals("custom.prebuilt", first.artifact.manifest.id)

        val second = PluginDevBuilder.build(
            sourceId = source.sourceId,
            sourceStore = store,
            sealArtifact = artifacts::seal,
            listArtifacts = artifacts::list,
        )
        assertTrue(second.unchanged)
        assertEquals(first.artifact.buildDigest, second.artifact.buildDigest)
    }

    @org.junit.jupiter.api.Tag("plugin-build")
    @Test
    fun `managed build compiles scaffolded project and reports compiler diagnostics on error`() {
        val sdkDir = tempDir.resolve("sdk")
        PluginDevContracts.stageSdkDirectory(sdkDir)
        val logDir = tempDir.resolve("logs")
        val projectDir = tempDir.resolve("managed-plugin")
        PluginDevScaffold.scaffold(
            PluginDevScaffoldRequest(
                targetDir = projectDir,
                pluginId = "custom.managed",
                name = "Managed Plugin",
                algorithmType = "custom.managed/scale",
                baseVersion = "0.1.0",
            )
        )

        val store = PluginDevSourceStore(tempDir.resolve("dev-sources.json"))
        val source = store.register(projectDir, PluginDevSourceMode.MANAGED_BUILD)
        val artifacts = PluginDevArtifactStore.Store(tempDir.resolve("artifacts"))

        val first = PluginDevBuilder.build(
            sourceId = source.sourceId,
            sourceStore = store,
            sdkDir = sdkDir,
            logDir = logDir,
            sealArtifact = artifacts::seal,
            listArtifacts = artifacts::list,
        )
        assertFalse(first.unchanged)
        assertTrue(first.artifact.manifest.version.startsWith("0.1.0+dev."))
        assertNotNull(first.logRef)

        val second = PluginDevBuilder.build(
            sourceId = source.sourceId,
            sourceStore = store,
            sdkDir = sdkDir,
            logDir = logDir,
            sealArtifact = artifacts::seal,
            listArtifacts = artifacts::list,
        )
        assertTrue(second.unchanged)

        // Introduce a compile error and verify file/line diagnostics + log_ref
        val workerFile = projectDir.resolve("src/main/kotlin/custom/managed/PluginWorker.kt")
        val originalSource = Files.readString(workerFile)
        Files.writeString(workerFile, originalSource.replace("mesh.opacity * factor", "undefinedSymbolHere"))

        val failed = assertThrows(PluginDevException::class.java) {
            PluginDevBuilder.build(
                sourceId = source.sourceId,
                sourceStore = store,
                sdkDir = sdkDir,
                logDir = logDir,
                sealArtifact = artifacts::seal,
                listArtifacts = artifacts::list,
            )
        }
        assertEquals("build_failed", failed.code)
        assertNotNull(failed.logRef)
        assertTrue(Files.isRegularFile(Path.of(failed.logRef)))
        assertTrue(failed.diagnostics.isNotEmpty(), "Expected compiler diagnostics, log=${Files.readString(Path.of(failed.logRef))}")
        assertTrue(failed.diagnostics.any { it.details["file"]?.jsonPrimitive?.content?.contains("PluginWorker.kt") == true })
    }

    @Test
    fun `parses kotlin compiler diagnostics for unix and windows paths`() {
        val log = """
            > Task :compileKotlin FAILED
            e: file:///C:/tmp/PluginWorker.kt:18:25 Unresolved reference 'badSymbol'.
            e: /tmp/PluginWorker.kt: (22, 9): Type mismatch.
        """.trimIndent()
        val parsed = PluginDevBuilder.parseCompilerDiagnostics(log)
        assertEquals(2, parsed.size)
        assertEquals(18, parsed[0].details["line"]?.jsonPrimitive?.content?.toInt())
        assertEquals(25, parsed[0].details["column"]?.jsonPrimitive?.content?.toInt())
        assertEquals(22, parsed[1].details["line"]?.jsonPrimitive?.content?.toInt())
        assertEquals(9, parsed[1].details["column"]?.jsonPrimitive?.content?.toInt())
    }
}
