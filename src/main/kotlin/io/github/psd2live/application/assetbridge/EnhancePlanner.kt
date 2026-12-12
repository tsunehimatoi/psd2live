package io.github.psd2live.application.assetbridge

import io.github.psd2live.application.WorkspaceLayoutState
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.isFullyTransparent
import io.github.psd2live.project.MaterialKind
import io.github.psd2live.project.WorkspaceDocument
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Built-in scaling preset strategies for [EnhancePlanner]. */
enum class EnhanceRulePreset {
    /** <256px -> 4x, 256..1024px -> 2x, >1024px -> skip (or 1x when configured). */
    SMART_TIERED,

    /** Uniform 2x for all eligible items. */
    UNIFORM_2X,

    /** Uniform 4x for all eligible items. */
    UNIFORM_4X,

    /** User-defined threshold table and/or semantic tag & per-item overrides. */
    CUSTOM_RULES,
}

/** Behavior when an item exceeds the large-image threshold under [EnhanceRulePreset.SMART_TIERED]. */
enum class LargeImageAction {
    SKIP,
    ENHANCE_1X,
}

/** Threshold rule: items with `max(width, height) <= maxLongEdge` receive [scale] (0 means skip). */
data class CustomRuleThreshold(
    val maxLongEdge: Int,
    val scale: Int,
) {
    init {
        require(maxLongEdge > 0) { "maxLongEdge must be positive" }
        require(scale >= 0) { "scale must be non-negative" }
    }
}

/** Scope selector for planning enhancement items from a workspace document or layout state. */
sealed interface EnhanceScope {
    data object AllBitmapLayers : EnhanceScope
    data class Layers(val layerIds: Set<String>) : EnhanceScope
    data class Materials(val materialIds: Set<String>) : EnhanceScope
}

/** Complete rule configuration for [EnhancePlanner]. */
data class EnhanceRuleConfig(
    val preset: EnhanceRulePreset = EnhanceRulePreset.SMART_TIERED,
    val customThresholds: List<CustomRuleThreshold> = defaultSmartThresholds(),
    val tagScaleOverrides: Map<String, Int> = emptyMap(),
    val itemScaleOverrides: Map<String, Int> = emptyMap(),
    val skipVectors: Boolean = true,
    val rerasterVectors: Boolean = false,
    val includeReferenceLayers: Boolean = false,
    val largeImageAction: LargeImageAction = LargeImageAction.SKIP,
    val maxOutputPixels: Long = AssetBridgeConstants.MAX_OUTPUT_PIXELS,
    val maxInputSide: Int = 4096,
    val supportedScales: Set<Int> = setOf(1, 2, 4),
) {
    companion object {
        fun defaultSmartThresholds(): List<CustomRuleThreshold> = listOf(
            CustomRuleThreshold(maxLongEdge = 255, scale = 4),
            CustomRuleThreshold(maxLongEdge = 1024, scale = 2),
        )
    }
}

/** Planned disposition of one deduplicated asset item. */
enum class EnhancePlanAction {
    PROCESS,
    SKIP_LARGE,
    SKIP_VECTOR,
    VECTOR_RERASTER,
    SKIP_REFERENCE,
    SKIP_EMPTY,
    SKIP_DISABLED,
}

/** Diagnostic flags attached to an [EnhancePlanItem] for preview UI and validation. */
enum class EnhancePlanFlag {
    CLAMPED_TO_16MP,
    CLAMPED_TO_MAX_INPUT_SIDE,
    DOWNGRADED_SCALE,
    SHARED_MATERIAL_DEDUPED,
    CACHE_HIT,
}

/** Neutral input descriptor consumed by [EnhancePlanner.plan]. */
data class EnhanceCandidate(
    val itemKey: String,
    val materialId: String? = null,
    val layerIds: List<String> = emptyList(),
    val displayName: String,
    val width: Int,
    val height: Int,
    val isVector: Boolean = false,
    val isReference: Boolean = false,
    val isEmpty: Boolean = false,
    val tags: Set<String> = emptySet(),
    val raster: LayerRaster? = null,
)

/** Deterministic dry-run execution item produced by [EnhancePlanner]. */
data class EnhancePlanItem(
    val itemKey: String,
    val materialId: String?,
    val layerIds: List<String>,
    val displayName: String,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val requestedScale: Int,
    val effectiveScale: Int,
    val targetWidth: Int,
    val targetHeight: Int,
    val action: EnhancePlanAction,
    val flags: Set<EnhancePlanFlag> = emptySet(),
    val enabled: Boolean = action == EnhancePlanAction.PROCESS || action == EnhancePlanAction.VECTOR_RERASTER,
    val raster: LayerRaster? = null,
) {
    val outputPixels: Long get() = targetWidth.toLong() * targetHeight.toLong()
}

/** Dry-run execution plan summarizing what will be processed, re-rasterized, deduplicated, or skipped. */
data class EnhancePlan(
    val items: List<EnhancePlanItem>,
    val totalInputCount: Int,
    val dedupedCount: Int,
) {
    val actionableItems: List<EnhancePlanItem>
        get() = items.filter { it.enabled && it.action == EnhancePlanAction.PROCESS }

    val vectorRerasterItems: List<EnhancePlanItem>
        get() = items.filter { it.enabled && it.action == EnhancePlanAction.VECTOR_RERASTER }

    val skippedItems: List<EnhancePlanItem>
        get() = items.filter { !it.enabled || (it.action != EnhancePlanAction.PROCESS && it.action != EnhancePlanAction.VECTOR_RERASTER) }

    val estimatedOutputPixels: Long
        get() = actionableItems.sumOf { it.outputPixels }
}

/**
 * Deterministic rule engine for asset enhancement.
 *
 * Performs shared-material deduplication, SVG/vector routing, reference-layer filtering,
 * tiered/custom scale assignment, and strict 16 MP output clamping before any provider runs.
 */
object EnhancePlanner {
    fun planFromDocument(
        document: WorkspaceDocument,
        scope: EnhanceScope = EnhanceScope.AllBitmapLayers,
        config: EnhanceRuleConfig = EnhanceRuleConfig(),
        capabilities: BridgeCapabilities? = null,
        cacheHitCheck: ((EnhancePlanItem) -> Boolean)? = null,
    ): EnhancePlan {
        val state = WorkspaceLayoutState(
            layout = document.layout,
            layers = document.source.layers,
            pendingLayerIds = document.layout.generation.pendingLayerIds,
            deletedLayerIds = document.deletedLayerIds,
            canvasWidth = document.source.widthPx,
            canvasHeight = document.source.heightPx,
        )
        val semanticTagsByLayer = document.layerOverrides.mapValues { (_, ov) ->
            buildSet {
                add(ov.tag.canonicalName.lowercase())
                add(ov.tag.name.lowercase())
                add(ov.tag.group.name.lowercase())
            }
        }
        return planFromLayoutState(
            state = state,
            scope = scope,
            config = config,
            capabilities = capabilities,
            extraLayerTags = semanticTagsByLayer,
            cacheHitCheck = cacheHitCheck,
        )
    }

    fun planFromLayoutState(
        state: WorkspaceLayoutState,
        scope: EnhanceScope = EnhanceScope.AllBitmapLayers,
        config: EnhanceRuleConfig = EnhanceRuleConfig(),
        capabilities: BridgeCapabilities? = null,
        extraLayerTags: Map<String, Set<String>> = emptyMap(),
        cacheHitCheck: ((EnhancePlanItem) -> Boolean)? = null,
    ): EnhancePlan {
        val library = state.layout.materials
        val liveLayers = state.layers.filter { it.id.raw !in state.deletedLayerIds }
        val candidates = when (scope) {
            is EnhanceScope.Materials -> {
                val layerRefsByMaterial = state.layout.layerMaterials
                    .filterKeys { layerId -> liveLayers.any { it.id.raw == layerId } }
                    .entries.groupBy({ it.value }, { it.key })
                scope.materialIds.mapNotNull { matId ->
                    val item = library.item(matId) ?: return@mapNotNull null
                    val refs = layerRefsByMaterial[matId].orEmpty().sorted()
                    val tags = buildSet {
                        item.tags.forEach { add(it.lowercase()) }
                        refs.forEach { lid ->
                            state.layout.layerTags[lid].orEmpty().forEach { add(it.lowercase()) }
                            extraLayerTags[lid].orEmpty().forEach { add(it.lowercase()) }
                        }
                    }
                    EnhanceCandidate(
                        itemKey = item.id,
                        materialId = item.id,
                        layerIds = refs,
                        displayName = item.name,
                        width = item.raster.width,
                        height = item.raster.height,
                        isVector = item.kind == MaterialKind.VECTOR,
                        isReference = item.reference,
                        isEmpty = item.raster.width <= 0 || item.raster.height <= 0 || item.raster.isFullyTransparent(),
                        tags = tags,
                        raster = item.raster,
                    )
                }
            }

            EnhanceScope.AllBitmapLayers, is EnhanceScope.Layers -> {
                val targetLayers = when (scope) {
                    EnhanceScope.AllBitmapLayers -> liveLayers
                    is EnhanceScope.Layers -> liveLayers.filter { it.id.raw in scope.layerIds }
                    is EnhanceScope.Materials -> emptyList()
                }
                targetLayers.map { layer ->
                    val layerId = layer.id.raw
                    val matId = state.layout.layerMaterials[layerId]
                    val mat = matId?.let(library::item)
                    val raster = mat?.raster ?: layer.raster
                    val tags = buildSet {
                        state.layout.layerTags[layerId].orEmpty().forEach { add(it.lowercase()) }
                        mat?.tags.orEmpty().forEach { add(it.lowercase()) }
                        extraLayerTags[layerId].orEmpty().forEach { add(it.lowercase()) }
                    }
                    EnhanceCandidate(
                        itemKey = mat?.id ?: layerId,
                        materialId = mat?.id,
                        layerIds = listOf(layerId),
                        displayName = mat?.name ?: layer.name,
                        width = raster.width,
                        height = raster.height,
                        isVector = mat?.kind == MaterialKind.VECTOR,
                        isReference = layerId in state.layout.referenceLayerIds || mat?.reference == true,
                        isEmpty = raster.width <= 0 || raster.height <= 0 || raster.isFullyTransparent(),
                        tags = tags,
                        raster = raster,
                    )
                }
            }
        }
        return plan(candidates, config, capabilities, cacheHitCheck)
    }

    /**
     * Builds a deterministic [EnhancePlan] from [candidates], deduplicating entries that share
     * the same non-null `materialId`.
     */
    fun plan(
        candidates: List<EnhanceCandidate>,
        config: EnhanceRuleConfig = EnhanceRuleConfig(),
        capabilities: BridgeCapabilities? = null,
        cacheHitCheck: ((EnhancePlanItem) -> Boolean)? = null,
    ): EnhancePlan {
        val effectiveMaxPixels = minOf(
            config.maxOutputPixels,
            capabilities?.maxOutputPixels ?: AssetBridgeConstants.MAX_OUTPUT_PIXELS,
            AssetBridgeConstants.MAX_OUTPUT_PIXELS,
        )
        val effectiveMaxInputSide = minOf(
            config.maxInputSide,
            capabilities?.maxInputSide ?: config.maxInputSide,
        )
        val supportedScales = (capabilities?.supportedScales ?: config.supportedScales)
            .filter { it >= 1 }
            .ifEmpty { listOf(1, 2, 4) }
            .sorted()

        val deduplicated = deduplicateByMaterial(candidates)
        val dedupedCount = (candidates.size - deduplicated.size).coerceAtLeast(0)

        val planItems = deduplicated.map { (candidate, wasDeduped) ->
            val flags = LinkedHashSet<EnhancePlanFlag>()
            if (wasDeduped) flags += EnhancePlanFlag.SHARED_MATERIAL_DEDUPED

            val item = evaluateCandidate(
                candidate = candidate,
                config = config,
                effectiveMaxPixels = effectiveMaxPixels,
                effectiveMaxInputSide = effectiveMaxInputSide,
                supportedScales = supportedScales,
                initialFlags = flags,
            )

            if (item.action == EnhancePlanAction.PROCESS && cacheHitCheck != null && cacheHitCheck(item)) {
                item.copy(flags = item.flags + EnhancePlanFlag.CACHE_HIT)
            } else {
                item
            }
        }

        return EnhancePlan(
            items = planItems,
            totalInputCount = candidates.size,
            dedupedCount = dedupedCount,
        )
    }

    private fun deduplicateByMaterial(candidates: List<EnhanceCandidate>): List<Pair<EnhanceCandidate, Boolean>> {
        val byKey = LinkedHashMap<String, MutableList<EnhanceCandidate>>()
        for (c in candidates) {
            val dedupKey = c.materialId?.let { "mat:$it" } ?: "item:${c.itemKey}"
            byKey.getOrPut(dedupKey) { ArrayList() }.add(c)
        }
        return byKey.values.map { group ->
            if (group.size == 1) {
                val single = group[0]
                single to (single.materialId != null && single.layerIds.size > 1)
            } else {
                val first = group.first()
                val mergedLayers = group.flatMap { it.layerIds }.distinct()
                val mergedTags = group.flatMapTo(LinkedHashSet()) { it.tags }
                val allReference = group.all { it.isReference }
                first.copy(
                    itemKey = first.materialId ?: first.itemKey,
                    layerIds = mergedLayers,
                    tags = mergedTags,
                    isReference = allReference,
                ) to true
            }
        }
    }

    private fun evaluateCandidate(
        candidate: EnhanceCandidate,
        config: EnhanceRuleConfig,
        effectiveMaxPixels: Long,
        effectiveMaxInputSide: Int,
        supportedScales: List<Int>,
        initialFlags: MutableSet<EnhancePlanFlag>,
    ): EnhancePlanItem {
        val w = candidate.width.coerceAtLeast(0)
        val h = candidate.height.coerceAtLeast(0)

        if (candidate.isEmpty || w <= 0 || h <= 0) {
            return EnhancePlanItem(
                itemKey = candidate.itemKey,
                materialId = candidate.materialId,
                layerIds = candidate.layerIds,
                displayName = candidate.displayName,
                sourceWidth = w,
                sourceHeight = h,
                requestedScale = 0,
                effectiveScale = 0,
                targetWidth = w,
                targetHeight = h,
                action = EnhancePlanAction.SKIP_EMPTY,
                flags = initialFlags,
                enabled = false,
                raster = candidate.raster,
            )
        }

        if (candidate.isReference && !config.includeReferenceLayers) {
            return EnhancePlanItem(
                itemKey = candidate.itemKey,
                materialId = candidate.materialId,
                layerIds = candidate.layerIds,
                displayName = candidate.displayName,
                sourceWidth = w,
                sourceHeight = h,
                requestedScale = 0,
                effectiveScale = 0,
                targetWidth = w,
                targetHeight = h,
                action = EnhancePlanAction.SKIP_REFERENCE,
                flags = initialFlags,
                enabled = false,
                raster = candidate.raster,
            )
        }

        if (candidate.isVector) {
            if (config.rerasterVectors) {
                val desiredScale = resolveRawScale(candidate, config).let { if (it <= 0) 2 else it }
                val clamped = clampDimensions(w, h, desiredScale, effectiveMaxPixels, supportedScales, initialFlags)
                return EnhancePlanItem(
                    itemKey = candidate.itemKey,
                    materialId = candidate.materialId,
                    layerIds = candidate.layerIds,
                    displayName = candidate.displayName,
                    sourceWidth = w,
                    sourceHeight = h,
                    requestedScale = desiredScale,
                    effectiveScale = clamped.effectiveScale,
                    targetWidth = clamped.targetWidth,
                    targetHeight = clamped.targetHeight,
                    action = EnhancePlanAction.VECTOR_RERASTER,
                    flags = initialFlags,
                    enabled = true,
                    raster = candidate.raster,
                )
            }
            if (config.skipVectors) {
                return EnhancePlanItem(
                    itemKey = candidate.itemKey,
                    materialId = candidate.materialId,
                    layerIds = candidate.layerIds,
                    displayName = candidate.displayName,
                    sourceWidth = w,
                    sourceHeight = h,
                    requestedScale = 0,
                    effectiveScale = 0,
                    targetWidth = w,
                    targetHeight = h,
                    action = EnhancePlanAction.SKIP_VECTOR,
                    flags = initialFlags,
                    enabled = false,
                    raster = candidate.raster,
                )
            }
        }

        val requestedScale = resolveRawScale(candidate, config)
        if (requestedScale <= 0) {
            val skipAction = if (hasExplicitZeroOverride(candidate, config)) {
                EnhancePlanAction.SKIP_DISABLED
            } else {
                EnhancePlanAction.SKIP_LARGE
            }
            return EnhancePlanItem(
                itemKey = candidate.itemKey,
                materialId = candidate.materialId,
                layerIds = candidate.layerIds,
                displayName = candidate.displayName,
                sourceWidth = w,
                sourceHeight = h,
                requestedScale = 0,
                effectiveScale = 0,
                targetWidth = w,
                targetHeight = h,
                action = skipAction,
                flags = initialFlags,
                enabled = false,
                raster = candidate.raster,
            )
        }

        if (maxOf(w, h) > effectiveMaxInputSide) {
            initialFlags += EnhancePlanFlag.CLAMPED_TO_MAX_INPUT_SIDE
        }

        val clamped = clampDimensions(w, h, requestedScale, effectiveMaxPixels, supportedScales, initialFlags)
        return EnhancePlanItem(
            itemKey = candidate.itemKey,
            materialId = candidate.materialId,
            layerIds = candidate.layerIds,
            displayName = candidate.displayName,
            sourceWidth = w,
            sourceHeight = h,
            requestedScale = requestedScale,
            effectiveScale = clamped.effectiveScale,
            targetWidth = clamped.targetWidth,
            targetHeight = clamped.targetHeight,
            action = EnhancePlanAction.PROCESS,
            flags = initialFlags,
            enabled = true,
            raster = candidate.raster,
        )
    }

    private fun hasExplicitZeroOverride(candidate: EnhanceCandidate, config: EnhanceRuleConfig): Boolean {
        if (config.itemScaleOverrides[candidate.itemKey] == 0) return true
        if (candidate.materialId != null && config.itemScaleOverrides[candidate.materialId] == 0) return true
        if (candidate.layerIds.any { config.itemScaleOverrides[it] == 0 }) return true
        return false
    }

    private fun resolveRawScale(candidate: EnhanceCandidate, config: EnhanceRuleConfig): Int {
        // 1. Per-item explicit override (highest priority)
        config.itemScaleOverrides[candidate.itemKey]?.let { return it }
        candidate.materialId?.let { config.itemScaleOverrides[it] }?.let { return it }
        for (lid in candidate.layerIds) {
            config.itemScaleOverrides[lid]?.let { return it }
        }

        // 2. Semantic/user tag override (if configured)
        if (config.tagScaleOverrides.isNotEmpty() && candidate.tags.isNotEmpty()) {
            val normalizedOverrides = config.tagScaleOverrides.entries.associate { it.key.lowercase() to it.value }
            val matched = candidate.tags.mapNotNull { tag ->
                normalizedOverrides[tag.lowercase()]
                    ?: normalizedOverrides.entries.firstOrNull { (k, _) -> tag.lowercase().contains(k) }?.value
            }
            if (matched.isNotEmpty()) {
                return matched.max()
            }
        }

        // 3. Preset rule engine
        val longEdge = maxOf(candidate.width, candidate.height)
        return when (config.preset) {
            EnhanceRulePreset.SMART_TIERED -> when {
                longEdge < 256 -> 4
                longEdge <= 1024 -> 2
                config.largeImageAction == LargeImageAction.ENHANCE_1X -> 1
                else -> 0
            }

            EnhanceRulePreset.UNIFORM_2X -> 2
            EnhanceRulePreset.UNIFORM_4X -> 4
            EnhanceRulePreset.CUSTOM_RULES -> {
                val sorted = config.customThresholds.sortedBy { it.maxLongEdge }
                sorted.firstOrNull { longEdge <= it.maxLongEdge }?.scale
                    ?: if (config.largeImageAction == LargeImageAction.ENHANCE_1X) 1 else 0
            }
        }
    }

    private data class ClampedSize(
        val effectiveScale: Int,
        val targetWidth: Int,
        val targetHeight: Int,
    )

    private fun clampDimensions(
        srcW: Int,
        srcH: Int,
        requestedScale: Int,
        maxOutputPixels: Long,
        supportedScales: List<Int>,
        flags: MutableSet<EnhancePlanFlag>,
    ): ClampedSize {
        val rawW = srcW.toLong() * requestedScale
        val rawH = srcH.toLong() * requestedScale
        if (rawW * rawH <= maxOutputPixels) {
            val snappedScale = snapSupportedScale(requestedScale, supportedScales)
            if (snappedScale != requestedScale) {
                flags += EnhancePlanFlag.DOWNGRADED_SCALE
            }
            val effW = srcW * snappedScale
            val effH = srcH * snappedScale
            if (effW.toLong() * effH.toLong() <= maxOutputPixels) {
                return ClampedSize(snappedScale, effW, effH)
            }
        }

        // Try stepping down scale first among supported scales < requestedScale
        val lowerCandidate = supportedScales
            .filter { it < requestedScale }
            .sortedDescending()
            .firstOrNull { s -> (srcW.toLong() * s) * (srcH.toLong() * s) <= maxOutputPixels }

        flags += EnhancePlanFlag.CLAMPED_TO_16MP
        if (lowerCandidate != null) {
            flags += EnhancePlanFlag.DOWNGRADED_SCALE
            return ClampedSize(
                effectiveScale = lowerCandidate,
                targetWidth = srcW * lowerCandidate,
                targetHeight = srcH * lowerCandidate,
            )
        }

        // Even the smallest supported scale exceeds maxOutputPixels: proportionally clamp target dimensions
        val basePixels = srcW.toDouble() * srcH.toDouble()
        val maxScaleFactor = sqrt(maxOutputPixels.toDouble() / basePixels.coerceAtLeast(1.0))
        var targetW = floor(srcW * maxScaleFactor).toInt().coerceAtLeast(1)
        var targetH = floor(srcH * maxScaleFactor).toInt().coerceAtLeast(1)
        while (targetW.toLong() * targetH.toLong() > maxOutputPixels) {
            if (targetW >= targetH && targetW > 1) targetW-- else if (targetH > 1) targetH-- else break
        }
        val effectiveScale = (targetW.toDouble() / srcW.coerceAtLeast(1)).roundToInt().coerceAtLeast(1)
        if (effectiveScale < requestedScale) {
            flags += EnhancePlanFlag.DOWNGRADED_SCALE
        }
        return ClampedSize(effectiveScale, targetW, targetH)
    }

    private fun snapSupportedScale(requested: Int, supportedScales: List<Int>): Int {
        if (requested in supportedScales) return requested
        return supportedScales.filter { it <= requested }.maxOrNull() ?: supportedScales.first()
    }
}
