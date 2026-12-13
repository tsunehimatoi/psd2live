package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR

/**
 * Canonical runtime mode identifiers for the unified 3-mode plugin architecture
 * plus legacy worker fallback.
 */
internal object ModifierPluginRuntimeModes {
    const val JVM_INPROCESS_V1: String = "jvm-inprocess-v1"
    const val WASM_INPROCESS_V1: String = "wasm-inprocess-v1"
    const val EXTERNAL_SERVICE_V1: String = "external-service-v1"
    const val LEGACY_WORKER: String = "jvm-worker"

    val supported: Set<String> = setOf(
        JVM_INPROCESS_V1,
        WASM_INPROCESS_V1,
        EXTERNAL_SERVICE_V1,
        LEGACY_WORKER,
    )
}

/**
 * Unified execution contract implemented by all plugin runtime backends
 * (`jvm-inprocess-v1`, `wasm-inprocess-v1`, `external-service-v1`).
 */
internal interface ModifierPluginRuntimeBackend : AutoCloseable {
    val runtimeMode: String

    fun supports(manifest: ModifierPluginManifest): Boolean = manifest.runtimeMode == runtimeMode

    fun evaluate(
        entry: InstalledModifierPlugin,
        algorithm: ModifierPluginAlgorithm,
        rig: RigIR,
        instance: RigModifierInstance,
        checkpoint: () -> Unit,
        store: ModifierPluginStore = ModifierPluginStore.shared,
        timeoutMillis: Long = 120_000,
        context: ModifierAlgorithmContext = ModifierAlgorithmContext.Empty,
        declaredParameters: List<Parameter> = emptyList(),
        resolveRasters: ModifierRasterResolver = RigModifierRasterAssets::resolve,
        session: ModifierPluginWorkers.Session? = null,
        executionGeneration: Long = session?.executionGeneration ?: 0L,
    ): RigIR

    fun evict(reference: ModifierPluginReference)

    fun evictByPluginId(pluginId: String): Int

    fun releaseCaches()
}

/**
 * Central dispatcher routing a plugin manifest to the appropriate [ModifierPluginRuntimeBackend].
 *
 * Legacy manifests with `runtimeMode == null` or `runtimeMode == "jvm-worker"` return `null`
 * from [backendFor] and fall back seamlessly to the standard worker-process path in
 * [ModifierPluginWorkers].
 */
internal object ModifierPluginRuntimeDispatcher {
    private val backends: List<ModifierPluginRuntimeBackend>
        get() = listOf(
            InProcessPluginRuntime.shared,
            WasmPluginRuntime.shared,
            ExternalServicePluginRuntime.shared,
        )

    fun backendFor(manifest: ModifierPluginManifest): ModifierPluginRuntimeBackend? =
        backends.firstOrNull { it.supports(manifest) }

    fun evictAll(reference: ModifierPluginReference) {
        InProcessPluginRuntime.shared.evict(reference)
        WasmPluginRuntime.shared.evict(reference)
        ExternalServicePluginRuntime.shared.evict(reference)
    }

    fun evictAllByPluginId(pluginId: String): Int =
        InProcessPluginRuntime.shared.evictByPluginId(pluginId) +
            WasmPluginRuntime.shared.evictByPluginId(pluginId) +
            ExternalServicePluginRuntime.shared.evictByPluginId(pluginId)

    fun releaseAllCaches() {
        InProcessPluginRuntime.shared.releaseCaches()
        WasmPluginRuntime.shared.releaseCaches()
        ExternalServicePluginRuntime.shared.releaseCaches()
    }
}
