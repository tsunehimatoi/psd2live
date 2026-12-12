package io.github.psd2live.application.assetbridge

import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.DashScopeProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GeminiNanoBananaProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.OpenAiCompatProvider
import io.github.psd2live.application.assetbridge.providers.ServerlessQueueProvider
import io.github.psd2live.application.assetbridge.providers.VolcengineArkProvider
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap

/** Outcome of executing one [EnhancePlanItem] through [AssetBridgeRunner]. */
data class EnhanceExecutionItemResult(
    val planItem: EnhancePlanItem,
    val output: BridgeItemOutput?,
    val error: String? = null,
    val elapsedMs: Long = 0L,
) {
    val succeeded: Boolean get() = output != null && error == null
}

/** Progress snapshot emitted while [AssetBridgeRunner] executes an [EnhancePlan]. */
data class EnhanceBatchProgress(
    val completedCount: Int,
    val totalCount: Int,
    val currentItemKey: String?,
    val currentDisplayName: String?,
    val itemProgress: Float,
    val statusMessage: String,
) {
    val overallProgress: Float
        get() = if (totalCount <= 0) 1f else ((completedCount + itemProgress.coerceIn(0f, 1f)) / totalCount.toFloat()).coerceIn(0f, 1f)
}

/**
 * Registry of all built-in and custom [ImageBridgeProvider] adapters.
 */
class AssetBridgeRegistry(
    val installer: AssetRuntimeInstaller = AssetRuntimeInstaller(),
    providers: List<ImageBridgeProvider> = defaultProviders(installer),
) {
    private val byId = ConcurrentHashMap<String, ImageBridgeProvider>()

    init {
        providers.forEach { byId[it.id] = it }
    }

    fun register(provider: ImageBridgeProvider) {
        byId[provider.id] = provider
    }

    fun get(id: String): ImageBridgeProvider? = byId[id]

    fun require(id: String): ImageBridgeProvider =
        byId[id] ?: throw AssetBridgeException("Unknown asset bridge provider: '$id'")

    fun all(): List<ImageBridgeProvider> = byId.values.sortedBy { providerOrder(it.id) }

    fun localProviders(): List<ImageBridgeProvider> = all().filter { it.isLocal }

    fun cloudProviders(): List<ImageBridgeProvider> = all().filterNot { it.isLocal }

    private fun providerOrder(id: String): Int = when (id) {
        BuiltInNcnnProvider.ID -> 0
        ComfyUiProvider.ID -> 1
        GeminiNanoBananaProvider.ID -> 2
        OpenAiCompatProvider.ID -> 3
        DashScopeProvider.ID -> 4
        VolcengineArkProvider.ID -> 5
        ServerlessQueueProvider.ID -> 6
        GenericCliProvider.ID -> 7
        ExternalHttpBridgeProvider.ID -> 8
        else -> 100
    }

    companion object {
        fun defaultProviders(installer: AssetRuntimeInstaller = AssetRuntimeInstaller()): List<ImageBridgeProvider> = listOf(
            BuiltInNcnnProvider(installer),
            ComfyUiProvider(),
            GeminiNanoBananaProvider(),
            OpenAiCompatProvider(),
            DashScopeProvider(),
            VolcengineArkProvider(),
            ServerlessQueueProvider(),
            GenericCliProvider(),
            ExternalHttpBridgeProvider(),
        )
    }
}

/**
 * High-level batch coordinator combining [AssetBridgeRegistry], [AssetBridgeCache], and [ImageBridgeProvider]
 * execution with per-item cache hits, progress reporting, and cancellation checkpointing.
 */
class AssetBridgeRunner(
    val registry: AssetBridgeRegistry = AssetBridgeRegistry(),
    val cache: AssetBridgeCache = AssetBridgeCache(),
) {
    /** Checks whether [item] already has a cached result for [profile] (used by [EnhancePlanner] dry-run preview). */
    fun isCached(
        item: EnhancePlanItem,
        profile: AssetBridgeProfile,
        alphaModeOverride: AlphaHandlingMode? = null,
    ): Boolean {
        val raster = item.raster ?: return false
        val provider = registry.get(profile.providerId) ?: return false
        val key = cacheKeyFor(raster.rgba, provider, profile.config, alphaModeOverride, item.effectiveScale, item.targetWidth, item.targetHeight)
        return cache.contains(key)
    }

    /** Executes all enabled [EnhancePlanAction.PROCESS] items in [plan], caching each completed item immediately. */
    suspend fun executePlan(
        plan: EnhancePlan,
        profile: AssetBridgeProfile,
        task: AssetTaskKind = AssetTaskKind.UPSCALE,
        alphaModeOverride: AlphaHandlingMode? = null,
        prompt: String? = null,
        useCache: Boolean = true,
        onProgress: (EnhanceBatchProgress) -> Unit = {},
        checkpoint: () -> Unit = {},
    ): List<EnhanceExecutionItemResult> {
        val provider = registry.require(profile.providerId)
        val validation = provider.validateConfig(profile.config)
        if (validation.isNotEmpty()) {
            throw AssetBridgeException("Invalid configuration for '${profile.name}': ${validation.joinToString("; ")}")
        }

        val items = plan.actionableItems
        val results = ArrayList<EnhanceExecutionItemResult>(items.size)

        for ((index, item) in items.withIndex()) {
            checkpoint()
            val raster = item.raster
            if (raster == null) {
                results += EnhanceExecutionItemResult(item, output = null, error = "Missing source raster for '${item.displayName}'")
                continue
            }
            val started = System.currentTimeMillis()
            val cacheKey = cacheKeyFor(
                srcRgba = raster.rgba,
                provider = provider,
                config = profile.config,
                alphaModeOverride = alphaModeOverride,
                scale = item.effectiveScale,
                targetWidth = item.targetWidth,
                targetHeight = item.targetHeight,
            )

            if (useCache) {
                val cached = cache.get(cacheKey)
                if (cached != null) {
                    onProgress(EnhanceBatchProgress(index + 1, items.size, item.itemKey, item.displayName, 1f, "Cache hit"))
                    results += EnhanceExecutionItemResult(item, cached, elapsedMs = System.currentTimeMillis() - started)
                    continue
                }
            }

            onProgress(EnhanceBatchProgress(index, items.size, item.itemKey, item.displayName, 0f, "Starting ${item.displayName}"))
            try {
                val output = provider.execute(
                    input = BridgeItemInput(
                        itemKey = item.itemKey,
                        displayName = item.displayName,
                        raster = raster,
                        targetScale = item.effectiveScale,
                        targetWidth = item.targetWidth,
                        targetHeight = item.targetHeight,
                        task = task,
                        alphaMode = alphaModeOverride,
                        prompt = prompt,
                    ),
                    config = profile.config,
                    onProgress = { frac, msg ->
                        onProgress(EnhanceBatchProgress(index, items.size, item.itemKey, item.displayName, frac, msg))
                    },
                    checkpoint = checkpoint,
                )
                if (useCache) {
                    runCatching { cache.put(cacheKey, output) }
                }
                results += EnhanceExecutionItemResult(item, output, elapsedMs = System.currentTimeMillis() - started)
                onProgress(EnhanceBatchProgress(index + 1, items.size, item.itemKey, item.displayName, 1f, "Done"))
            } catch (e: InterruptedException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                results += EnhanceExecutionItemResult(
                    planItem = item,
                    output = null,
                    error = AssetBridgeSecrets.redact(e.message ?: e::class.simpleName.orEmpty()),
                    elapsedMs = System.currentTimeMillis() - started,
                )
            }
        }
        return results
    }

    internal fun cacheKeyFor(
        srcRgba: ByteArray,
        provider: ImageBridgeProvider,
        config: JsonObject,
        alphaModeOverride: AlphaHandlingMode?,
        scale: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): String {
        val alphaMode = alphaModeOverride
            ?: config["alphaMode"]?.jsonPrimitive?.contentOrNull?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: provider.capabilities.defaultAlphaMode
        val modelId = config["modelId"]?.jsonPrimitive?.contentOrNull
            ?: config["model"]?.jsonPrimitive?.contentOrNull
            ?: config["modelMode"]?.jsonPrimitive?.contentOrNull
            ?: "default"
        val normalizedParams = canonicalParamsWithoutSecrets(config)
        return cache.computeKey(
            srcRgbaBytes = srcRgba,
            providerId = provider.id,
            modelId = modelId,
            normalizedParamsJson = normalizedParams,
            alphaMode = alphaMode,
            targetScale = scale,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )
    }

    private fun canonicalParamsWithoutSecrets(config: JsonObject): String {
        fun clean(obj: JsonObject): JsonObject = JsonObject(
            obj.entries
                .filterNot { (k, _) -> AssetBridgeSecrets.isSecretKey(k) || k in NON_CACHE_KEYS }
                .sortedBy { it.key }
                .associate { (k, v) -> k to (if (v is JsonObject) clean(v) else v) as JsonElement },
        )
        return clean(config).toString()
    }

    companion object {
        private val NON_CACHE_KEYS = setOf("timeoutSeconds", "pollIntervalMs", "maxPollAttempts", "httpProxy", "headers")
    }
}
