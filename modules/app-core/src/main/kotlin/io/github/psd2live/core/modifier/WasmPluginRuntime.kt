/** Pure-JVM WebAssembly modifier plugin runtime built on Chicory. */
package io.github.psd2live.core.modifier

import com.dylibso.chicory.runtime.ImportValues
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.WasmModule
import io.github.psd2live.algorithm.worker.AlgorithmResultValidation
import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Files
import java.util.concurrent.CancellationException

/**
 * Pure-JVM WebAssembly plugin runtime (`runtimeMode = "wasm-inprocess-v1"`).
 *
 * Uses Chicory (pure JVM, zero native libraries) to execute `.wasm` modifier plugins inside a
 * strict memory-safe sandbox with zero host filesystem or network imports.
 *
 * ### WASM Plugin ABI (`wasm-inprocess-v1`)
 * Required exports:
 * - `memory`: linear WebAssembly memory
 * - `psd2live_alloc(size: i32) -> ptr: i32`: allocates `size` bytes in linear memory for request JSON
 * - `psd2live_execute(ptr: i32, len: i32) -> packed: i64`: executes the modifier on the UTF-8 JSON
 *   request at `[ptr, ptr + len)` and returns `(outPtr.toLong() shl 32) or (outLen.toLong() and 0xFFFF_FFFFL)`
 *
 * Optional export:
 * - `psd2live_dealloc(ptr: i32, len: i32)`: frees request/response buffers after exchange
 *
 * ### Zero File Locks / Hot-Unload
 * `.wasm` binaries are read completely into heap byte arrays and parsed once into immutable
 * [WasmModule] instances. No file descriptors are retained on disk, so plugins can be hot-unloaded,
 * replaced, or deleted on Windows at any time.
 */
class WasmPluginRuntime(
    private val maxLoadedModules: Int = DEFAULT_MAX_LOADED_MODULES,
) : ModifierPluginRuntimeBackend {
    init {
        require(maxLoadedModules > 0) { "maxLoadedModules must be positive" }
    }

    override val runtimeMode: String = RUNTIME_MODE

    companion object {
        const val RUNTIME_MODE: String = ModifierPluginRuntimeModes.WASM_INPROCESS_V1
        const val EXPORT_ALLOC: String = "psd2live_alloc"
        const val EXPORT_EXECUTE: String = "psd2live_execute"
        const val EXPORT_DEALLOC: String = "psd2live_dealloc"

        private const val DEFAULT_MAX_LOADED_MODULES = 64
        private const val WASM_PAGE_BYTES = 65_536L
        private const val MAX_REQUEST_BYTES = 16 * 1024 * 1024
        private const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024

        val shared: WasmPluginRuntime by lazy {
            WasmPluginRuntime().also { runtime ->
                Runtime.getRuntime().addShutdownHook(Thread {
                    runQuietly { runtime.close() }
                })
            }
        }

        fun isWasm(manifest: ModifierPluginManifest): Boolean = manifest.runtimeMode == RUNTIME_MODE

        fun resolveWasmRelativePath(manifest: ModifierPluginManifest): String {
            manifest.wasmModule?.takeIf { it.isNotBlank() }?.let { return it }
            val candidates = manifest.files.keys.filter { it.endsWith(".wasm", ignoreCase = true) }.sorted()
            require(candidates.isNotEmpty()) {
                "WASM plugin ${manifest.id}@${manifest.version} contains no .wasm payload"
            }
            require(candidates.size == 1) {
                "WASM plugin ${manifest.id}@${manifest.version} contains multiple .wasm payloads; declare wasmModule in plugin.json"
            }
            return candidates.single()
        }
    }

    private data class CachedModule(
        val reference: ModifierPluginReference,
        val module: WasmModule,
        val wasmRelativePath: String,
    )

    private val lock = Any()
    private val cache = LinkedHashMap<ModifierPluginReference, CachedModule>(16, 0.75f, true)
    @Volatile private var closed = false

    fun loadedReferences(): Set<ModifierPluginReference> = synchronized(lock) { cache.keys.toSet() }

    fun unload(reference: ModifierPluginReference): Boolean = synchronized(lock) {
        cache.remove(reference) != null
    }

    override fun evict(reference: ModifierPluginReference) {
        unload(reference)
    }

    override fun evictByPluginId(pluginId: String): Int = synchronized(lock) {
        val matching = cache.keys.filter { it.id == pluginId }
        matching.forEach { cache.remove(it) }
        matching.size
    }

    override fun releaseCaches() {
        synchronized(lock) { cache.clear() }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            cache.clear()
        }
    }

    override fun evaluate(
        entry: InstalledModifierPlugin,
        algorithm: ModifierPluginAlgorithm,
        rig: RigIR,
        instance: RigModifierInstance,
        checkpoint: () -> Unit,
        store: ModifierPluginStore,
        timeoutMillis: Long,
        context: ModifierAlgorithmContext,
        declaredParameters: List<Parameter>,
        resolveRasters: ModifierRasterResolver,
        session: ModifierPluginWorkers.Session?,
        executionGeneration: Long,
    ): RigIR {
        require(isWasm(entry.manifest)) {
            "Plugin ${entry.reference.id}@${entry.reference.version} does not declare runtimeMode=$RUNTIME_MODE"
        }
        check(!closed) { "WasmPluginRuntime is closed" }
        store.requireAvailable(entry.reference)
        checkpoint()

        val cached = loadOrGetModule(entry, store)
        val input = ModifierInputCache.project(rig, algorithm.reads + algorithm.writes)
        val requestJson = encodeRequest(algorithm, input, instance, context, declaredParameters)
        val requestBytes = requestJson.toString().toByteArray(Charsets.UTF_8)
        require(requestBytes.size <= MAX_REQUEST_BYTES) {
            "WASM plugin request exceeds size limit (${requestBytes.size} bytes)"
        }

        val responseJson = RigBuildProfile.stage("plugin wasm evaluate") {
            RigBuildProfile.count("plugin wasm evaluations")
            executeInSandbox(entry, cached.module, requestBytes, checkpoint)
        }

        checkpoint()
        responseJson["error"]?.jsonPrimitive?.contentOrNull?.let { msg ->
            throw IllegalStateException("${entry.manifest.name}: $msg")
        }
        val commands = responseJson["commands"]?.jsonArray
            ?: throw IllegalStateException("WASM plugin ${entry.manifest.name} response must contain 'commands' or 'error'")

        val output = ModifierPluginOutput.apply(rig, instance, algorithm, commands, checkpoint, declaredParameters)
        AlgorithmResultValidation.validate(output)
        val validated = ModifierPluginOutput.validate(rig, output, instance, algorithm, declaredParameters)
        store.requireAvailable(entry.reference)
        checkpoint()
        return validated
    }

    private fun loadOrGetModule(entry: InstalledModifierPlugin, store: ModifierPluginStore): CachedModule {
        synchronized(lock) {
            check(!closed) { "WasmPluginRuntime is closed" }
            cache[entry.reference]?.let { return it }
        }
        val verified = store.workerPackage(entry.reference)
        val relPath = resolveWasmRelativePath(verified.manifest)
        val wasmFile = ModifierPluginStore.inside(verified.directory, relPath)
        val bytes = RigBuildProfile.stage("plugin wasm load") { Files.readAllBytes(wasmFile) }
        val module = try {
            Parser.parse(bytes)
        } catch (failure: Throwable) {
            throw IllegalStateException("Failed to parse WASM module $relPath for ${entry.reference.id}: ${failure.message}", failure)
        }
        val fresh = CachedModule(verified.reference, module, relPath)
        synchronized(lock) {
            check(!closed) { "WasmPluginRuntime is closed" }
            cache[verified.reference] = fresh
            if (cache.size > maxLoadedModules) {
                val eldest = cache.entries.iterator().next().key
                if (eldest != verified.reference) cache.remove(eldest)
            }
        }
        return fresh
    }

    private fun executeInSandbox(
        entry: InstalledModifierPlugin,
        module: WasmModule,
        requestBytes: ByteArray,
        checkpoint: () -> Unit,
    ): JsonObject {
        checkpoint()
        val wasmInstance = try {
            // Strict sandbox: empty host imports -> zero filesystem, network, or process access.
            Instance.builder(module)
                .withImportValues(ImportValues.empty())
                .build()
        } catch (failure: Throwable) {
            throw IllegalStateException(
                "WASM plugin ${entry.manifest.name} failed sandbox instantiation: ${failure.message}",
                failure,
            )
        }

        val memory = wasmInstance.memory()
            ?: throw IllegalStateException("WASM plugin ${entry.manifest.name} does not export linear memory")
        val allocFn = runCatching { wasmInstance.export(EXPORT_ALLOC) }.getOrNull()
            ?: throw IllegalStateException("WASM plugin ${entry.manifest.name} missing required export '$EXPORT_ALLOC'")
        val executeFn = runCatching { wasmInstance.export(EXPORT_EXECUTE) }.getOrNull()
            ?: throw IllegalStateException("WASM plugin ${entry.manifest.name} missing required export '$EXPORT_EXECUTE'")
        val deallocFn = runCatching { wasmInstance.export(EXPORT_DEALLOC) }.getOrNull()

        var requestPtr = -1
        var responsePtr = -1
        var responseLen = 0
        try {
            val allocResult = allocFn.apply(requestBytes.size.toLong())
            require(allocResult.isNotEmpty()) { "$EXPORT_ALLOC returned no pointer" }
            requestPtr = allocResult[0].toInt()
            val memoryBytes = memory.pages().toLong() * WASM_PAGE_BYTES
            require(requestPtr >= 0 && requestPtr.toLong() + requestBytes.size.toLong() <= memoryBytes) {
                "WASM plugin $EXPORT_ALLOC returned out-of-bounds pointer $requestPtr for ${requestBytes.size} bytes (memory=$memoryBytes)"
            }
            memory.write(requestPtr, requestBytes)

            checkpoint()
            val execResult = executeFn.apply(requestPtr.toLong(), requestBytes.size.toLong())
            require(execResult.isNotEmpty()) { "$EXPORT_EXECUTE returned no result" }
            val packed = execResult[0]
            responsePtr = (packed ushr 32).toInt()
            responseLen = (packed and 0xFFFF_FFFFL).toInt()

            val postExecMemoryBytes = memory.pages().toLong() * WASM_PAGE_BYTES
            require(responsePtr >= 0 && responseLen >= 0 && responseLen <= MAX_RESPONSE_BYTES) {
                "WASM plugin $EXPORT_EXECUTE returned invalid response slice (ptr=$responsePtr, len=$responseLen)"
            }
            require(responsePtr.toLong() + responseLen.toLong() <= postExecMemoryBytes) {
                "WASM plugin $EXPORT_EXECUTE response slice exceeds linear memory (ptr=$responsePtr, len=$responseLen, memory=$postExecMemoryBytes)"
            }

            val responseBytes = memory.readBytes(responsePtr, responseLen)
            val responseText = responseBytes.toString(Charsets.UTF_8)
            return Json.parseToJsonElement(responseText).jsonObject
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("WASM plugin evaluation interrupted").apply { initCause(interrupted) }
        } catch (failure: IllegalStateException) {
            throw failure
        } catch (failure: IllegalArgumentException) {
            throw failure
        } catch (failure: Throwable) {
            throw IllegalStateException(
                "WASM plugin ${entry.manifest.name} trapped during execution: ${failure.message}",
                failure,
            )
        } finally {
            if (deallocFn != null) {
                if (requestPtr >= 0) runBestEffort("WasmPluginRuntime.deallocRequest") {
                    deallocFn.apply(requestPtr.toLong(), requestBytes.size.toLong())
                }
                if (responsePtr >= 0 && responseLen > 0) runBestEffort("WasmPluginRuntime.deallocResponse") {
                    deallocFn.apply(responsePtr.toLong(), responseLen.toLong())
                }
            }
        }
    }

    private fun encodeRequest(
        algorithm: ModifierPluginAlgorithm,
        input: RigIR,
        instance: RigModifierInstance,
        context: ModifierAlgorithmContext,
        declaredParameters: List<Parameter>,
    ): JsonObject = buildJsonObject {
        put("protocol", 1)
        put("runtimeMode", RUNTIME_MODE)
        put("type", algorithm.type)
        put("version", instance.version)
        put("instance", instance.id)
        put("config", instance.config)
        putJsonArray("targets") {
            instance.targets.forEach { target ->
                addJsonObject {
                    put("kind", target.kind)
                    put("id", target.id)
                }
            }
        }
        putJsonArray("parameters") {
            input.parameters.forEach { param ->
                addJsonObject {
                    put("id", param.id)
                    put("name", param.name)
                    put("min", param.min)
                    put("max", param.max)
                    put("default", param.default)
                }
            }
        }
        if (declaredParameters.isNotEmpty()) {
            putJsonArray("declared_parameters") {
                declaredParameters.forEach { param ->
                    addJsonObject {
                        put("id", param.id)
                        put("name", param.name)
                        put("min", param.min)
                        put("max", param.max)
                        put("default", param.default)
                    }
                }
            }
        }
        putJsonArray("meshes") {
            input.meshes.forEach { mesh ->
                addJsonObject {
                    put("id", mesh.id)
                    put("name", mesh.name)
                    put("drawOrder", mesh.drawOrder)
                    put("opacity", mesh.opacity)
                    put("invertMask", mesh.invertMask)
                    putJsonArray("maskedBy") { mesh.maskedBy.forEach { add(it) } }
                }
            }
        }
        if (context != ModifierAlgorithmContext.Empty) {
            put("context", context.values)
        }
    }
}
