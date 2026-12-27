package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.prefs.Preferences
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class WasmAndExternalRuntimeTest {

    // ---- Minimal WebAssembly 1.0 binary encoder for real end-to-end Chicory tests ----

    private fun uleb128(value: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        do {
            var b = v and 0x7F
            v = v ushr 7
            if (v != 0) b = b or 0x80
            out.write(b)
        } while (v != 0)
        return out.toByteArray()
    }

    private fun sleb128(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        var more = true
        while (more) {
            var b = (v and 0x7FL).toInt()
            v = v shr 7
            val signBitSet = (b and 0x40) != 0
            if ((v == 0L && !signBitSet) || (v == -1L && signBitSet)) {
                more = false
            } else {
                b = b or 0x80
            }
            out.write(b)
        }
        return out.toByteArray()
    }

    private fun section(id: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id)
        out.write(uleb128(payload.size))
        out.write(payload)
        return out.toByteArray()
    }

    private fun wasmString(s: String): ByteArray {
        val bytes = s.toByteArray(Charsets.UTF_8)
        return uleb128(bytes.size) + bytes
    }

    /**
     * Builds a real, valid WebAssembly 1.0 module implementing the `wasm-inprocess-v1` ABI:
     * - `memory`: 1 page (64 KiB)
     * - `psd2live_alloc(size: i32) -> i32`: returns buffer offset 4096
     * - `psd2live_execute(ptr: i32, len: i32) -> i64`: either executes `unreachable` (when [trap] is true)
     *   or returns packed `(1024L shl 32) | responseBytes.size` pointing at the embedded UTF-8 JSON response.
     */
    private fun buildMinimalWasmModule(responseJson: String, trap: Boolean = false): ByteArray {
        val responseBytes = responseJson.toByteArray(Charsets.UTF_8)
        val responseOffset = 1024
        val packedResult = (responseOffset.toLong() shl 32) or (responseBytes.size.toLong() and 0xFFFF_FFFFL)

        // Type section (id=1): 2 function types
        // type 0: (i32) -> (i32)
        // type 1: (i32, i32) -> (i64)
        val typePayload = ByteArrayOutputStream().apply {
            write(uleb128(2))
            write(byteArrayOf(0x60, 0x01, 0x7F, 0x01, 0x7F))
            write(byteArrayOf(0x60, 0x02, 0x7F, 0x7F, 0x01, 0x7E))
        }.toByteArray()

        // Function section (id=3): func 0 -> type 0, func 1 -> type 1
        val funcPayload = byteArrayOf(0x02, 0x00, 0x01)

        // Memory section (id=5): 1 memory, min=1 page
        val memPayload = byteArrayOf(0x01, 0x00, 0x01)

        // Export section (id=7): memory, psd2live_alloc, psd2live_execute
        val exportPayload = ByteArrayOutputStream().apply {
            write(uleb128(3))
            write(wasmString("memory")); write(0x02); write(uleb128(0))
            write(wasmString("psd2live_alloc")); write(0x00); write(uleb128(0))
            write(wasmString("psd2live_execute")); write(0x00); write(uleb128(1))
        }.toByteArray()

        // Code section (id=10)
        val allocBody = ByteArrayOutputStream().apply {
            write(0x00) // 0 locals
            write(0x41); write(sleb128(4096L)) // i32.const 4096
            write(0x0B) // end
        }.toByteArray()

        val execBody = ByteArrayOutputStream().apply {
            write(0x00) // 0 locals
            if (trap) {
                write(0x00) // unreachable
            } else {
                write(0x42); write(sleb128(packedResult)) // i64.const packedResult
            }
            write(0x0B) // end
        }.toByteArray()

        val codePayload = ByteArrayOutputStream().apply {
            write(uleb128(2))
            write(uleb128(allocBody.size)); write(allocBody)
            write(uleb128(execBody.size)); write(execBody)
        }.toByteArray()

        // Data section (id=11): active segment at offset 1024 in memory 0
        val dataPayload = ByteArrayOutputStream().apply {
            write(uleb128(1))
            write(0x00) // memory index 0
            write(0x41); write(sleb128(responseOffset.toLong())); write(0x0B) // offset expr
            write(uleb128(responseBytes.size))
            write(responseBytes)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)) // \0asm v1
            write(section(1, typePayload))
            write(section(3, funcPayload))
            write(section(5, memPayload))
            write(section(7, exportPayload))
            write(section(10, codePayload))
            write(section(11, dataPayload))
        }.toByteArray()
    }

    private fun buildWasmWithForbiddenImport(): ByteArray {
        val typePayload = byteArrayOf(0x01, 0x60, 0x00, 0x00)
        // Import section (id=2): import env.steal_files : func type 0
        val importPayload = ByteArrayOutputStream().apply {
            write(uleb128(1))
            write(wasmString("env"))
            write(wasmString("steal_files"))
            write(0x00) // func
            write(uleb128(0))
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
            write(section(1, typePayload))
            write(section(2, importPayload))
        }.toByteArray()
    }

    private fun packageWasmPluginZip(
        workDir: Path,
        pluginId: String,
        version: String,
        algorithmType: String,
        wasmBytes: ByteArray,
    ): Path {
        val manifest = ModifierPluginManifest(
            protocol = 1,
            id = pluginId,
            version = version,
            name = "WASM Test Plugin",
            commands = emptyMap(),
            files = mapOf("plugin.wasm" to ModifierPluginStore.hash(wasmBytes)),
            algorithms = listOf(
                ModifierPluginAlgorithm(
                    type = algorithmType,
                    version = 1,
                    name = "WASM Opacity",
                    targets = setOf("mesh"),
                    reads = setOf("mesh"),
                    writes = setOf("mesh"),
                    configSchema = buildJsonObject { put("type", "object") },
                    defaults = buildJsonObject {},
                ),
            ),
            runtimeMode = WasmPluginRuntime.RUNTIME_MODE,
            wasmModule = "plugin.wasm",
        )
        val manifestBytes = Json { encodeDefaults = true }
            .encodeToString(ModifierPluginManifest.serializer(), manifest)
            .toByteArray(Charsets.UTF_8)
        val zipPath = workDir.resolve("$pluginId-$version.zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("plugin.wasm"))
            zip.write(wasmBytes)
            zip.closeEntry()
        }
        return zipPath
    }

    private fun testStore(root: Path): ModifierPluginStore =
        ModifierPluginStore(root, Preferences.userRoot().node("psd2live-wasm-ext-test-${UUID.randomUUID()}"))

    private val sampleRig = RigIR(
        canvas = Canvas(256f, 256f),
        parameters = emptyList(),
        meshes = listOf(
            Mesh("m1", "Body", null, geometry = null, offsets = null, opacity = 1f),
        ),
    )

    @Test
    fun wasmPluginExecutesRealBinaryEndToEndAndHotUnloadsWithZeroFileLocks() {
        val workDir = Files.createTempDirectory("wasm-e2e-test-")
        try {
            val store = testStore(workDir.resolve("store"))
            val wasmBytes = buildMinimalWasmModule(
                """{"commands":[{"op":"mesh_opacity","id":"m1","value":0.42}]}""",
            )
            val zip = packageWasmPluginZip(workDir, "wasm.opacity", "1.0.0", "wasm.opacity/set", wasmBytes)
            val installed = store.install(zip.toString())
            val algorithm = installed.manifest.algorithms.single()
            val instance = RigModifierInstance("w1", algorithm.type, 1, listOf(ModifierTarget("mesh", "m1")))

            // Execute through unified dispatcher (ModifierPluginWorkers -> WasmPluginRuntime).
            val result = ModifierPluginWorkers.evaluate(
                entry = installed,
                algorithm = algorithm,
                rig = sampleRig,
                instance = instance,
                checkpoint = {},
                store = store,
            )
            assertEquals(0.42f, result.meshes.single { it.id == "m1" }.opacity)
            assertTrue(installed.reference in WasmPluginRuntime.shared.loadedReferences())

            // Hot-unload must release all references and leave zero file locks on Windows.
            assertTrue(WasmPluginRuntime.shared.unload(installed.reference))
            assertFalse(installed.reference in WasmPluginRuntime.shared.loadedReferences())
            val wasmFileOnDisk = installed.directory.resolve("plugin.wasm")
            assertTrue(Files.deleteIfExists(wasmFileOnDisk), "Original .wasm file must not be locked after unload")
        } finally {
            ModifierPluginStore.deleteTree(workDir)
        }
    }

    @Test
    fun wasmPluginTrapAndForbiddenHostImportsAreContained() {
        val workDir = Files.createTempDirectory("wasm-sandbox-test-")
        try {
            val store = testStore(workDir.resolve("store"))

            // 1. Trapping WASM module (unreachable instruction) -> contained without crashing JVM.
            val trapWasm = buildMinimalWasmModule("", trap = true)
            val trapZip = packageWasmPluginZip(workDir, "wasm.trap", "1.0.0", "wasm.trap/boom", trapWasm)
            val trapEntry = store.install(trapZip.toString())
            val trapAlg = trapEntry.manifest.algorithms.single()
            val trapInstance = RigModifierInstance("t1", trapAlg.type, 1, listOf(ModifierTarget("mesh", "m1")))

            WasmPluginRuntime().use { runtime ->
                val ex = assertFailsWith<IllegalStateException> {
                    runtime.evaluate(trapEntry, trapAlg, sampleRig, trapInstance, {}, store)
                }
                assertTrue(ex.message.orEmpty().contains("trap", ignoreCase = true))
            }

            // 2. Module requesting host import -> rejected by empty sandbox ImportValues.
            val importWasm = buildWasmWithForbiddenImport()
            val importZip = packageWasmPluginZip(workDir, "wasm.import", "1.0.0", "wasm.import/escape", importWasm)
            val importEntry = store.install(importZip.toString())
            val importAlg = importEntry.manifest.algorithms.single()
            val importInstance = RigModifierInstance("i1", importAlg.type, 1, listOf(ModifierTarget("mesh", "m1")))

            WasmPluginRuntime().use { runtime ->
                val ex = assertFailsWith<IllegalStateException> {
                    runtime.evaluate(importEntry, importAlg, sampleRig, importInstance, {}, store)
                }
                assertTrue(ex.message.orEmpty().contains("sandbox", ignoreCase = true))
            }
        } finally {
            ModifierPluginStore.deleteTree(workDir)
        }
    }

    private fun compileExternalWorkerJar(workDir: Path, mainClass: String, crashWithExitCode: Int?): Path {
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
        val buildDir = Files.createTempDirectory(workDir, "ext-worker-")
        val srcFile = buildDir.resolve("$mainClass.java")
        val body = if (crashWithExitCode != null) {
            """
            System.err.println("CUDA out of memory: simulated GPU OOM");
            System.exit($crashWithExitCode);
            """.trimIndent()
        } else {
            """
            java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8));
            java.io.BufferedWriter writer = new java.io.BufferedWriter(new java.io.OutputStreamWriter(System.out, java.nio.charset.StandardCharsets.UTF_8));
            String artifacts = System.getenv("PSD2LIVE_EXTERNAL_ARTIFACTS");
            String modelsDir = System.getenv("PSD2LIVE_MODELS_DIR");
            String runtimesDir = System.getenv("PSD2LIVE_RUNTIMES_DIR");
            if (artifacts == null || !artifacts.contains("face_seg.onnx") || modelsDir == null || runtimesDir == null) {
                System.err.println("Missing external artifact environment variables");
                System.exit(42);
            }
            String line;
            while ((line = reader.readLine()) != null) {
                // Extract numeric request id from protocol 1 JSON line
                int idIdx = line.indexOf("\"id\":");
                int comma = line.indexOf(',', idIdx);
                String idVal = line.substring(idIdx + 5, comma).trim();
                String resp = "{\"protocol\":1,\"id\":" + idVal + ",\"commands\":[{\"op\":\"mesh_opacity\",\"id\":\"m1\",\"value\":0.77}]}";
                writer.write(resp);
                writer.newLine();
                writer.flush();
            }
            """.trimIndent()
        }
        Files.writeString(
            srcFile,
            """
            public final class $mainClass {
                public static void main(String[] args) throws Exception {
                    $body
                }
            }
            """.trimIndent(),
        )
        val classesDir = Files.createDirectories(buildDir.resolve("classes"))
        val code = compiler.run(null, null, null, "-d", classesDir.toString(), srcFile.toString())
        assertEquals(0, code, "Failed to compile synthetic external worker")

        val jarPath = buildDir.resolve("worker.jar")
        val jarManifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MAIN_CLASS] = mainClass
        }
        JarOutputStream(Files.newOutputStream(jarPath), jarManifest).use { jar ->
            val clsFile = classesDir.resolve("$mainClass.class")
            jar.putNextEntry(JarEntry("$mainClass.class"))
            jar.write(Files.readAllBytes(clsFile))
            jar.closeEntry()
        }
        return jarPath
    }

    private fun packageExternalServiceZip(
        workDir: Path,
        pluginId: String,
        version: String,
        algorithmType: String,
        workerJar: Path,
        externalArtifacts: List<ExternalArtifactRef>,
    ): Path {
        val jarBytes = Files.readAllBytes(workerJar)
        val manifest = ModifierPluginManifest(
            protocol = 1,
            id = pluginId,
            version = version,
            name = "External AI Service Test",
            commands = mapOf("jvm" to listOf("\$JAVA", "-jar", "worker.jar")),
            files = mapOf("worker.jar" to ModifierPluginStore.hash(jarBytes)),
            algorithms = listOf(
                ModifierPluginAlgorithm(
                    type = algorithmType,
                    version = 1,
                    name = "External AI Op",
                    targets = setOf("mesh"),
                    reads = setOf("mesh"),
                    writes = setOf("mesh"),
                    configSchema = buildJsonObject { put("type", "object") },
                    defaults = buildJsonObject {},
                ),
            ),
            runtimeMode = ExternalServicePluginRuntime.RUNTIME_MODE,
            embedPolicy = PluginEmbedPolicy.EXTERNAL_ONLY,
            externalArtifacts = externalArtifacts,
        )
        val manifestBytes = Json { encodeDefaults = true }
            .encodeToString(ModifierPluginManifest.serializer(), manifest)
            .toByteArray(Charsets.UTF_8)
        val zipPath = workDir.resolve("$pluginId-$version.zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("worker.jar"))
            zip.write(jarBytes)
            zip.closeEntry()
        }
        return zipPath
    }

    @Test
    fun externalServiceResolvesSharedArtifactPoolsAndContainsProcessCrash() {
        val workDir = Files.createTempDirectory("ext-service-test-")
        try {
            val poolRoot = workDir.resolve("psd2live-home")
            val pool = ExternalArtifactPool(poolRoot)

            val modelBytes = "onnx-fake-weights-v1".toByteArray(Charsets.UTF_8)
            val modelSha = ModifierPluginStore.hash(modelBytes)
            val modelPath = pool.modelsDir.resolve(modelSha).resolve("face_seg.onnx")
            Files.createDirectories(modelPath.parent)
            Files.write(modelPath, modelBytes)

            val runtimeBytes = "python-ort-runtime-v1".toByteArray(Charsets.UTF_8)
            val runtimeSha = ModifierPluginStore.hash(runtimeBytes)
            val runtimePath = pool.runtimesDir.resolve("ort_env.bin")
            Files.createDirectories(runtimePath.parent)
            Files.write(runtimePath, runtimeBytes)

            val modelRef = ExternalArtifactRef("face_seg.onnx", modelSha, "https://example.invalid/face_seg.onnx", modelBytes.size.toLong(), "onnx")
            val runtimeRef = ExternalArtifactRef("ort_env.bin", runtimeSha, "https://example.invalid/ort_env.bin", runtimeBytes.size.toLong(), "python")

            // 1. Verify shared pool resolution (models/ and runtimes/).
            val resolved = pool.resolveAll(listOf(modelRef, runtimeRef))
            assertEquals("models", resolved[0].poolName)
            assertEquals(modelPath.toAbsolutePath().normalize(), resolved[0].path)
            assertEquals("runtimes", resolved[1].poolName)
            assertEquals(runtimePath.toAbsolutePath().normalize(), resolved[1].path)

            // 2. Missing or mismatched SHA-256 must fail cleanly before process launch.
            val badRef = modelRef.copy(sha256 = "0".repeat(64))
            assertFailsWith<MissingExternalArtifactException> { pool.resolve(badRef) }

            val store = testStore(workDir.resolve("store"))
            val runtime = ExternalServicePluginRuntime(pool)

            // 3. Successful isolated execution with injected PSD2LIVE_EXTERNAL_ARTIFACTS env.
            val okJar = compileExternalWorkerJar(workDir, "OkExternalWorker", crashWithExitCode = null)
            val okZip = packageExternalServiceZip(workDir, "ext.ok", "1.0.0", "ext.ok/infer", okJar, listOf(modelRef, runtimeRef))
            val okEntry = store.install(okZip.toString())
            val okAlg = okEntry.manifest.algorithms.single()
            val okInstance = RigModifierInstance("e1", okAlg.type, 1, listOf(ModifierTarget("mesh", "m1")))
            try {
                val out = runtime.evaluate(okEntry, okAlg, sampleRig, okInstance, {}, store)
                assertEquals(0.77f, out.meshes.single { it.id == "m1" }.opacity)
            } finally {
                ModifierPluginWorkers.stop(okEntry.reference)
            }

            // 4. Crashing / GPU OOM worker process is contained without crashing the host JVM.
            val crashJar = compileExternalWorkerJar(workDir, "CrashExternalWorker", crashWithExitCode = 137)
            val crashZip = packageExternalServiceZip(workDir, "ext.crash", "1.0.0", "ext.crash/oom", crashJar, listOf(modelRef))
            val crashEntry = store.install(crashZip.toString())
            val crashAlg = crashEntry.manifest.algorithms.single()
            val crashInstance = RigModifierInstance("e2", crashAlg.type, 1, listOf(ModifierTarget("mesh", "m1")))

            val crashEx = assertFailsWith<ExternalServiceCrashException> {
                runtime.evaluate(crashEntry, crashAlg, sampleRig, crashInstance, {}, store)
            }
            assertEquals("ext.crash", crashEx.pluginId)
            assertTrue(crashEx.details.contains("CUDA out of memory", ignoreCase = true) || crashEx.details.contains("exited", ignoreCase = true))
        } finally {
            ModifierPluginStore.deleteTree(workDir)
        }
    }

    @Test
    fun sourceArtworkViewV1AbiRoundTripAndContextAdapter() {
        val artwork = SourceArtworkViewV1(
            abiVersion = 1,
            canvasWidth = 2048,
            canvasHeight = 2048,
            layers = listOf(
                SourceLayerSnapshotV1(
                    layerId = "layer_face",
                    name = "Face Base",
                    bounds = SourceLayerBoundsV1(400f, 300f, 500f, 600f),
                    semanticTags = listOf("FACE"),
                    parentId = "Head",
                    opacity = 1.0f,
                    visible = true,
                    anchorX = 650f,
                    anchorY = 600f,
                ),
                SourceLayerSnapshotV1(
                    layerId = "layer_eye_l",
                    name = "Eye L",
                    bounds = SourceLayerBoundsV1(520f, 480f, 90f, 60f),
                    semanticTags = listOf("EYE", "side:LEFT"),
                    parentId = "Head/Eyes",
                    opacity = 0.95f,
                    visible = true,
                    anchorX = 565f,
                    anchorY = 510f,
                ),
            ),
        )

        // JSON string round-trip
        val encoded = SourceArtworkViewV1.toJsonString(artwork)
        val decoded = SourceArtworkViewV1.fromJsonString(encoded)
        assertEquals(artwork, decoded)
        assertEquals(1, decoded.abiVersion)
        assertEquals(900f, decoded.layerById("layer_face")?.bounds?.right)
        assertEquals(listOf("layer_eye_l"), decoded.layersByTag("side:LEFT").map { it.layerId })
        assertNull(decoded.layerById("nonexistent"))

        // Standalone context round-trip
        val standaloneCtx = artwork.toContext()
        assertEquals(SourceArtworkAbiV1.SCHEMA, standaloneCtx.values["schema"]?.jsonPrimitive?.content)
        assertEquals(artwork, SourceArtworkViewV1.fromContext(standaloneCtx))

        // Attached context preserves existing keys
        val existingCtx = ModifierAlgorithmContext(
            values = buildJsonObject { put("custom_key", "preserved") },
        )
        val attached = artwork.attachTo(existingCtx)
        assertEquals("preserved", attached.values["custom_key"]?.jsonPrimitive?.content)
        assertEquals(artwork, SourceArtworkViewV1.fromContext(attached))
        assertNull(SourceArtworkViewV1.fromContext(ModifierAlgorithmContext.Empty))

        // Contract validation rejects invalid ABI version and duplicate IDs
        assertFailsWith<IllegalArgumentException> {
            SourceArtworkViewV1(abiVersion = 2, canvasWidth = 100, canvasHeight = 100)
        }
        assertFailsWith<IllegalArgumentException> {
            SourceArtworkViewV1(
                canvasWidth = 100,
                canvasHeight = 100,
                layers = listOf(artwork.layers[0], artwork.layers[0]),
            )
        }
    }
}
