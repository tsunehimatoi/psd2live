/** Atlas density, tile pin, budget, pack, takeover, and manual conflict validation helpers for [WorkspaceTextureEdits]. */
package io.github.psd2live.application.atlas

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.atlas.IslandMaskBuilder
import io.github.psd2live.core.atlas.PageBitmaskGrid
import io.github.psd2live.core.atlas.UvIsland
import io.github.psd2live.core.atlas.UvIslandExtractor
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasLockConflict
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.serialization.json.JsonObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

private fun overrideKeysForLayer(document: WorkspaceDocument, layerId: String): List<String> {
    val meshIds = document.scene.meshes.filter { it.layerId == layerId }.map { it.id }
    return if (meshIds.isNotEmpty()) meshIds else listOf(layerId)
}

private fun islandIdsForLayers(
    document: WorkspaceDocument,
    layerIds: Collection<String>,
    plan: AtlasLayoutPlan? = document.atlas.plan,
): Set<String> {
    val resolvedPlan = plan ?: return emptySet()
    val targetKeys = LinkedHashSet<String>()
    for (lid in layerIds) {
        targetKeys += lid
        targetKeys += overrideKeysForLayer(document, lid)
    }
    val out = LinkedHashSet<String>()
    for (placement in resolvedPlan.placements.values) {
        if (placement.islandId in targetKeys || placement.meshIds.any { it in targetKeys }) {
            out += placement.islandId
        }
    }
    return out
}

internal fun atlasDensityEdit(
    document: WorkspaceDocument,
    model: RigPreviewModel,
    edit: WorkspaceTextureEdit.SetPixelDensity,
    checkCancelled: () -> Unit = {},
): WorkspaceDocument {
    checkCancelled()
    require(edit.layerIds.size in 1..128 && edit.layerIds.distinct().size == edit.layerIds.size) { "Give 1..128 unique layer ids" }
    edit.density?.let {
        require(it.isFinite() && it in WorkspaceTextureEdits.MIN_DENSITY..WorkspaceTextureEdits.MAX_DENSITY) {
            "Density must lie in ${WorkspaceTextureEdits.MIN_DENSITY}..${WorkspaceTextureEdits.MAX_DENSITY}"
        }
    }
    edit.layerIds.forEach { WorkspaceTextureEdits.requireTextureLayer(document, model, it) }
    val nextDensity = edit.density ?: 1f
    val overrides = document.atlas.overrides.toMutableMap()
    for (layerId in edit.layerIds) {
        for (key in overrideKeysForLayer(document, layerId)) {
            val cur = overrides[key] ?: AtlasIslandOverride()
            val updated = cur.copy(density = nextDensity, locked = edit.lock ?: cur.locked)
            if (updated.isDefault) overrides.remove(key) else overrides[key] = updated
        }
    }
    if (document.atlas.mode == AtlasMode.EXTERNAL) {
        return document.withAtlas(document.atlas.copy(overrides = overrides))
    }
    val config = document.atlas.config
    if (document.atlas.mode == AtlasMode.MANUAL) {
        val basePlan = document.atlas.plan?.takeIf { it.placements.isNotEmpty() }
            ?: model.atlas.plan?.takeIf { it.placements.isNotEmpty() }
        if (basePlan != null) {
            val targetKeys = LinkedHashSet<String>()
            for (lid in edit.layerIds) {
                targetKeys += lid
                targetKeys += overrideKeysForLayer(document, lid)
            }
            val islands = if (document.scene.meshes.isNotEmpty()) {
                UvIslandExtractor.extractFromMeshes(
                    assets = document.assets,
                    meshes = document.scene.meshes,
                    config = config,
                    overrides = overrides,
                    existingPlacements = basePlan.placements,
                    checkCancelled = checkCancelled,
                )
            } else emptyList()
            val islandById = islands.associateBy { it.id }
            val resizedIslandIds = LinkedHashSet<String>()
            val updatedPlacements = basePlan.placements.mapValues { (islandId, placement) ->
                checkCancelled()
                val targeted = islandId in targetKeys || placement.meshIds.any { it in targetKeys }
                if (!targeted || placement.kind != AtlasIslandKind.NORMAL) {
                    placement
                } else {
                    resizedIslandIds += islandId
                    val island = islandById[islandId]
                    val locked = island?.locked ?: (
                        overrides[islandId]?.locked
                            ?: placement.meshIds.any { overrides[it]?.locked == true }
                        )
                    val density = island?.density ?: nextDensity
                    val nextScale = density * (if (locked) 1f else basePlan.fit)
                    val (nextW, nextH, nextRotOffX, nextRotOffY) = recomputePlacementGeometry(
                        placement = placement,
                        island = island,
                        targetRot = AtlasIslandPlacement.normalizeAngleDeg(placement.rotationDeg),
                        scaleX = nextScale,
                        scaleY = nextScale,
                        config = config,
                    )
                    placement.copy(
                        width = nextW,
                        height = nextH,
                        scaleX = nextScale,
                        scaleY = nextScale,
                        rotatedOffsetX = nextRotOffX,
                        rotatedOffsetY = nextRotOffY,
                    )
                }
            }
            val nextPages = expandAdaptivePagesForPlacements(basePlan.pages, updatedPlacements.values, config)
            val candidatePlan = basePlan.copy(
                mode = AtlasMode.MANUAL,
                config = config,
                pages = nextPages,
                placements = updatedPlacements,
                lockedConflicts = emptyList(),
            )
            val validatedPlan = validateManualPlanConflicts(candidatePlan, islands, config, resizedIslandIds, checkCancelled)
            return document.withAtlas(AtlasState(mode = AtlasMode.MANUAL, config = config, overrides = overrides, plan = validatedPlan))
        }
    }
    val nextAtlas = resolveAtlasState(
        document = document,
        config = config,
        mode = document.atlas.mode,
        overrides = overrides,
        keepExistingPlan = false,
        repackOnlyIds = null,
        checkCancelled = checkCancelled,
    )
    return document.withAtlas(nextAtlas)
}

internal fun atlasTileEdit(
    document: WorkspaceDocument,
    model: RigPreviewModel,
    edit: WorkspaceTextureEdit.SetTile,
    checkCancelled: () -> Unit = {},
): WorkspaceDocument {
    checkCancelled()
    WorkspaceTextureEdits.requireTextureLayer(document, model, edit.layerId)
    val config = document.atlas.config
    val pin = edit.pin
    val keys = overrideKeysForLayer(document, edit.layerId)
    if (pin != null) {
        val hasPlacement = edit.layerId in model.atlas.placementByLayerId ||
            document.atlas.plan?.placements?.values?.any { p ->
                p.islandId == edit.layerId || keys.any { it in p.meshIds }
            } == true
        require(hasPlacement) { "Layer ${edit.layerId} has no atlas tile to pin" }
        require(pin.page in 0 until config.maxPages) { "Page ${pin.page} is outside the budget of ${config.maxPages} page(s)" }
    }
    val overrides = document.atlas.overrides.toMutableMap()
    for (key in keys) {
        val cur = overrides[key] ?: AtlasIslandOverride()
        val updated = cur.copy(locked = pin != null)
        if (updated.isDefault) overrides.remove(key) else overrides[key] = updated
    }
    if (pin == null) {
        val currentPlan = document.atlas.plan
        val nextPlan = if (currentPlan != null && document.atlas.mode == AtlasMode.MANUAL && document.scene.meshes.isNotEmpty()) {
            val islands = UvIslandExtractor.extractFromMeshes(
                assets = document.assets,
                meshes = document.scene.meshes,
                config = config,
                overrides = overrides,
                existingPlacements = currentPlan.placements,
                checkCancelled = checkCancelled,
            )
            validateManualPlanConflicts(currentPlan, islands, config, emptySet(), checkCancelled)
        } else currentPlan
        return document.withAtlas(AtlasState(mode = document.atlas.mode, config = config, overrides = overrides, plan = nextPlan))
    }
    val basePlan = document.atlas.plan?.takeIf { it.placements.isNotEmpty() }
        ?: model.atlas.plan?.takeIf { it.placements.isNotEmpty() }
        ?: if (document.scene.meshes.isNotEmpty()) {
            AtlasEngine.solve(
                assets = document.assets,
                meshes = document.scene.meshes,
                config = config,
                mode = if (document.atlas.mode == AtlasMode.EXTERNAL) AtlasMode.AUTO else document.atlas.mode,
                overrides = document.atlas.overrides,
                checkCancelled = checkCancelled,
            ).first
        } else null
    requireNotNull(basePlan) { "Layer ${edit.layerId} has no atlas plan to pin" }
    val islands = if (document.scene.meshes.isNotEmpty()) {
        UvIslandExtractor.extractFromMeshes(
            assets = document.assets,
            meshes = document.scene.meshes,
            config = config,
            overrides = overrides,
            existingPlacements = basePlan.placements,
            checkCancelled = checkCancelled,
        )
    } else emptyList()
    val islandById = islands.associateBy { it.id }
    val targetRot = AtlasIslandPlacement.normalizeAngleDeg(pin.rotation)
    val movedIslandIds = LinkedHashSet<String>()
    val updatedPlacements = basePlan.placements.mapValues { (islandId, placement) ->
        checkCancelled()
        if (keys.any { it in placement.meshIds } || placement.islandId == edit.layerId) {
            movedIslandIds += islandId
            val (nextW, nextH, nextRotOffX, nextRotOffY) = recomputePlacementGeometry(
                placement = placement,
                island = islandById[islandId],
                targetRot = targetRot,
                scaleX = placement.scaleX,
                scaleY = placement.scaleY,
                config = config,
            )
            placement.copy(
                page = pin.page,
                x = pin.x,
                y = pin.y,
                width = nextW,
                height = nextH,
                rotationDeg = targetRot,
                rotatedOffsetX = nextRotOffX,
                rotatedOffsetY = nextRotOffY,
            )
        } else placement
    }
    val rawPages = if (pin.page >= basePlan.pages.size) {
        basePlan.pages + (basePlan.pages.size..pin.page).map { idx ->
            val defaultDim = if (config.shrinkTailPage) AtlasPackConfig.MIN_PAGE_SIZE else config.pageSize
            AtlasPageSpec(idx, defaultDim, defaultDim)
        }
    } else basePlan.pages
    val nextPages = expandAdaptivePagesForPlacements(rawPages, updatedPlacements.values, config)
    val candidatePlan = basePlan.copy(
        mode = AtlasMode.MANUAL,
        config = config,
        pages = nextPages,
        placements = updatedPlacements,
        lockedConflicts = emptyList(),
    )
    val validatedPlan = validateManualPlanConflicts(candidatePlan, islands, config, movedIslandIds, checkCancelled)
    val nextAtlas = AtlasState(mode = AtlasMode.MANUAL, config = config, overrides = overrides, plan = validatedPlan)
    return document.withAtlas(nextAtlas)
}

/**
 * When adaptive page sizing ([AtlasPackConfig.shrinkTailPage]) is active in `MANUAL` mode, grows any
 * adaptively shrunk page up to the smallest Cubism power-of-two tier (`<= config.pageSize`) enclosing a
 * manually moved or upscaled placement so valid edits within the page budget ceiling succeed cleanly.
 */
private fun expandAdaptivePagesForPlacements(
    pages: List<AtlasPageSpec>,
    placements: Collection<AtlasIslandPlacement>,
    config: AtlasPackConfig,
): List<AtlasPageSpec> {
    if (!config.shrinkTailPage || pages.isEmpty()) return pages
    val next = pages.toMutableList()
    var changed = false
    for (p in placements) {
        if (p.page !in next.indices) continue
        val spec = next[p.page]
        if (p.x < 0 || p.y < 0) continue
        val reqW = p.x.toLong() + p.width.toLong()
        val reqH = p.y.toLong() + p.height.toLong()
        if (reqW <= spec.width && reqH <= spec.height) continue
        val needed = maxOf(reqW, reqH)
        if (needed > config.pageSize) continue
        var dim = AtlasPackConfig.MIN_PAGE_SIZE
        while (dim < needed && dim < config.pageSize) dim = dim shl 1
        dim = dim.coerceAtMost(config.pageSize)
        if (dim != spec.width || dim != spec.height) {
            next[p.page] = AtlasPageSpec(spec.index, dim, dim)
            changed = true
        }
    }
    return if (changed) next else pages
}

private data class RotatedPlacementGeometry(
    val width: Int,
    val height: Int,
    val rotatedOffsetX: Float,
    val rotatedOffsetY: Float,
)

private fun recomputePlacementGeometry(
    placement: AtlasIslandPlacement,
    island: UvIsland?,
    targetRot: Float,
    scaleX: Float,
    scaleY: Float,
    config: AtlasPackConfig,
): RotatedPlacementGeometry {
    if (placement.kind != AtlasIslandKind.NORMAL) {
        return RotatedPlacementGeometry(placement.width, placement.height, 0f, 0f)
    }
    if (island != null) {
        val baseCore = IslandMaskBuilder.buildBaseCore(island, targetRot, scaleX, config, scaleY)
        return RotatedPlacementGeometry(
            width = ceil(baseCore.baseSpanX).toInt().coerceAtLeast(1),
            height = ceil(baseCore.baseSpanY).toInt().coerceAtLeast(1),
            rotatedOffsetX = baseCore.baseRotatedOffsetX,
            rotatedOffsetY = baseCore.baseRotatedOffsetY,
        )
    }
    val normRot = AtlasIslandPlacement.normalizeAngleDeg(targetRot)
    val sw = placement.sourceWidth * scaleX
    val sh = placement.sourceHeight * scaleY
    return when (normRot) {
        0f, 180f -> RotatedPlacementGeometry(
            width = ceil(sw).toInt().coerceAtLeast(1),
            height = ceil(sh).toInt().coerceAtLeast(1),
            rotatedOffsetX = 0f,
            rotatedOffsetY = 0f,
        )
        90f, -90f -> RotatedPlacementGeometry(
            width = ceil(sh).toInt().coerceAtLeast(1),
            height = ceil(sw).toInt().coerceAtLeast(1),
            rotatedOffsetX = 0f,
            rotatedOffsetY = 0f,
        )
        else -> {
            val rad = Math.toRadians(normRot.toDouble())
            val c = abs(cos(rad)).toFloat()
            val s = abs(sin(rad)).toFloat()
            RotatedPlacementGeometry(
                width = ceil(sw * c + sh * s).toInt().coerceAtLeast(1),
                height = ceil(sw * s + sh * c).toInt().coerceAtLeast(1),
                rotatedOffsetX = 0f,
                rotatedOffsetY = 0f,
            )
        }
    }
}

private fun validateManualPlanConflicts(
    plan: AtlasLayoutPlan,
    islands: List<UvIsland>,
    config: AtlasPackConfig,
    prioritizedIds: Set<String>,
    checkCancelled: () -> Unit = {},
): AtlasLayoutPlan {
    val islandById = islands.associateBy { it.id }
    val orderedPlacements = ArrayList<AtlasIslandPlacement>(plan.placements.size)
    for ((id, p) in plan.placements) if (id !in prioritizedIds) orderedPlacements += p
    for ((id, p) in plan.placements) if (id in prioritizedIds) orderedPlacements += p

    val cell = config.cellSizePx
    val marginCells = IslandMaskBuilder.ceilDiv(config.safetyMarginPx, cell)
    val grids = HashMap<Int, PageBitmaskGrid>()
    val placedBoxes = ArrayList<AtlasIslandPlacement>()
    val conflicts = ArrayList<AtlasLockConflict>()
    val conflictIds = LinkedHashSet<String>()

    for (p in orderedPlacements) {
        checkCancelled()
        val pageSpec = plan.pages.getOrNull(p.page)
        val outOfBounds = p.page !in 0 until config.maxPages ||
            pageSpec == null ||
            p.x < 0 || p.y < 0 ||
            p.x + p.width > pageSpec.width ||
            p.y + p.height > pageSpec.height
        if (outOfBounds) {
            if (conflictIds.add(p.islandId)) {
                conflicts += AtlasLockConflict(
                    p.islandId,
                    "Locked island lies outside page bounds at (${p.x}, ${p.y}) on page ${p.page}",
                )
            }
            continue
        }
        val island = islandById[p.islandId]
        if (island != null) {
            val mask = IslandMaskBuilder.buildMask(island, p.rotationDeg, p.scaleX, p.scaleY, config)
            val grid = grids.getOrPut(p.page) {
                PageBitmaskGrid((pageSpec.width / cell).coerceAtLeast(1), (pageSpec.height / cell).coerceAtLeast(1))
            }
            val placeCx = (p.x / cell) - marginCells
            val placeCy = (p.y / cell) - marginCells
            if (grid.collidesClipped(mask, placeCx, placeCy)) {
                if (conflictIds.add(p.islandId)) {
                    conflicts += AtlasLockConflict(
                        p.islandId,
                        "Locked island overlaps neighbor at (${p.x}, ${p.y}) on page ${p.page}",
                    )
                }
            }
            grid.stamp(mask, placeCx, placeCy)
        } else {
            val pad = config.safetyMarginPx
            val overlaps = placedBoxes.any { other ->
                other.page == p.page &&
                    p.x < other.x + other.width + pad && other.x < p.x + p.width + pad &&
                    p.y < other.y + other.height + pad && other.y < p.y + p.height + pad
            }
            if (overlaps && conflictIds.add(p.islandId)) {
                conflicts += AtlasLockConflict(
                    p.islandId,
                    "Locked island overlaps neighbor at (${p.x}, ${p.y}) on page ${p.page}",
                )
            }
            placedBoxes += p
        }
    }
    return plan.copy(lockedConflicts = conflicts)
}

internal fun atlasBudgetEdit(
    document: WorkspaceDocument,
    @Suppress("UNUSED_PARAMETER") model: RigPreviewModel,
    edit: WorkspaceTextureEdit.SetBudget,
    checkCancelled: () -> Unit = {},
): WorkspaceDocument {
    checkCancelled()
    require(
        edit.pageSize != null || edit.maxPages != null || edit.padding != null || edit.auto != null ||
            edit.bleedEdgeColors != null || edit.rotationMode != null || edit.compressUniformRegions != null ||
            edit.allowHollowNesting != null || edit.shrinkTailPage != null,
    ) { "Give page_size, max_pages, padding, auto, or a packing policy option" }
    edit.pageSize?.let { require(it in WorkspaceTextureEdits.pageSizes) { "page_size must be a power of two in 256..16384" } }
    edit.maxPages?.let { require(it in 1..64) { "max_pages must lie in 1..64" } }
    edit.padding?.let { require(it in 0..32) { "padding must lie in 0..32" } }
    val current = document.atlas.config
    val nextConfig = current.copy(
        pageSize = edit.pageSize ?: current.pageSize,
        maxPages = edit.maxPages ?: current.maxPages,
        safetyMarginPx = edit.padding ?: current.safetyMarginPx,
        bleedEdgeColors = edit.bleedEdgeColors ?: current.bleedEdgeColors,
        rotationMode = edit.rotationMode ?: current.rotationMode,
        compressUniformRegions = edit.compressUniformRegions ?: current.compressUniformRegions,
        allowHollowNesting = edit.allowHollowNesting ?: current.allowHollowNesting,
        shrinkTailPage = edit.shrinkTailPage ?: current.shrinkTailPage,
    )
    val nextSettings = JsonObject(document.settings + (WorkspaceSettingsCodec.ATLAS to WorkspaceSettingsCodec.encodeAtlasConfig(nextConfig)))
    val nextMode = when (edit.auto) {
        true -> AtlasMode.AUTO
        false -> AtlasMode.MANUAL
        null -> document.atlas.mode
    }
    val budgeted = document.copy(settings = nextSettings)
    if (nextMode == AtlasMode.EXTERNAL) {
        return budgeted.withAtlas(budgeted.atlas.copy(config = nextConfig))
    }
    val keepExisting = nextMode == AtlasMode.MANUAL && document.atlas.mode != AtlasMode.EXTERNAL
    val nextAtlas = resolveAtlasState(
        document = budgeted,
        config = nextConfig,
        mode = nextMode,
        overrides = budgeted.atlas.overrides,
        keepExistingPlan = keepExisting,
        checkCancelled = checkCancelled,
    )
    if (edit.auto == false && document.atlas.mode == AtlasMode.EXTERNAL) {
        val plan = nextAtlas.plan
        if (plan != null && (plan.pages.size > nextConfig.maxPages || plan.lockedConflicts.isNotEmpty())) {
            throw IllegalArgumentException(
                "The textures do not fit the atlas budget even at the smallest scale; raise the page size or page count",
            )
        }
    }
    return budgeted.withAtlas(nextAtlas)
}

internal fun atlasPackEdit(
    document: WorkspaceDocument,
    model: RigPreviewModel,
    edit: WorkspaceTextureEdit.Pack,
    checkCancelled: () -> Unit = {},
): WorkspaceDocument {
    checkCancelled()
    edit.layerIds?.let { ids ->
        require(ids.isNotEmpty() && ids.distinct().size == ids.size) { "Give unique layer ids to arrange" }
        ids.forEach {
            require(it in model.atlas.placementByLayerId || document.scene.meshes.any { m -> m.id == it || m.layerId == it }) {
                "Layer $it has no atlas tile"
            }
        }
    }
    val config = document.atlas.config
    val keepExisting = edit.layerIds != null && document.atlas.mode != AtlasMode.EXTERNAL
    val baselinePlan = if (keepExisting) {
        document.atlas.plan?.takeIf { it.placements.isNotEmpty() }
            ?: model.atlas.plan?.takeIf { it.placements.isNotEmpty() }
            ?: if (document.scene.meshes.isNotEmpty()) {
                AtlasEngine.solve(
                    assets = document.assets,
                    meshes = document.scene.meshes,
                    config = config,
                    mode = document.atlas.mode,
                    overrides = document.atlas.overrides,
                    checkCancelled = checkCancelled,
                ).first
            } else null
    } else null
    val overrides = document.atlas.overrides.toMutableMap()
    val targetKeys: List<String> = if (edit.layerIds != null) {
        edit.layerIds.flatMap { overrideKeysForLayer(document, it) }.distinct()
    } else {
        (document.scene.meshes.map { it.id } + document.source.layers.map { it.id.raw }).distinct()
    }
    for (key in targetKeys) {
        val cur = overrides[key] ?: AtlasIslandOverride()
        val updated = cur.copy(shaped = edit.byMesh)
        if (updated.isDefault) overrides.remove(key) else overrides[key] = updated
    }
    val repackIds = edit.layerIds?.let { islandIdsForLayers(document, it, baselinePlan) }
    val nextAtlas = resolveAtlasState(
        document = document,
        config = config,
        mode = AtlasMode.MANUAL,
        overrides = overrides,
        keepExistingPlan = keepExisting,
        repackOnlyIds = repackIds,
        existingPlanOverride = baselinePlan,
        checkCancelled = checkCancelled,
    )
    val plan = nextAtlas.plan
    if (plan != null && (plan.pages.size > config.maxPages || plan.lockedConflicts.isNotEmpty())) {
        throw IllegalArgumentException(
            "The textures do not fit the atlas budget even at the smallest scale; raise the page size or page count",
        )
    }
    return document.withAtlas(nextAtlas)
}

internal fun atlasTakeOverEdit(
    document: WorkspaceDocument,
    @Suppress("UNUSED_PARAMETER") model: RigPreviewModel,
    edit: WorkspaceTextureEdit.TakeOver,
    checkCancelled: () -> Unit = {},
): WorkspaceDocument {
    checkCancelled()
    val config = document.atlas.config
    val nextSettings = if (WorkspaceSettingsCodec.ATLAS in document.settings) document.settings
        else JsonObject(document.settings + (WorkspaceSettingsCodec.ATLAS to WorkspaceSettingsCodec.encodeAtlasConfig(config)))
    val nextMode = if (edit.auto) AtlasMode.AUTO else AtlasMode.MANUAL
    val overrides = document.atlas.overrides.toMutableMap()
    val targetKeys = (document.scene.meshes.map { it.id } + document.source.layers.map { it.id.raw }).distinct()
    for (key in targetKeys) {
        val cur = overrides[key] ?: AtlasIslandOverride()
        val updated = cur.copy(shaped = edit.byMesh)
        if (updated.isDefault) overrides.remove(key) else overrides[key] = updated
    }
    val budgeted = document.copy(settings = nextSettings)
    val nextAtlas = resolveAtlasState(
        document = budgeted,
        config = config,
        mode = nextMode,
        overrides = overrides,
        keepExistingPlan = false,
        checkCancelled = checkCancelled,
    )
    return budgeted.withAtlas(nextAtlas)
}

private fun resolveAtlasState(
    document: WorkspaceDocument,
    config: AtlasPackConfig,
    mode: AtlasMode,
    overrides: Map<String, AtlasIslandOverride>,
    keepExistingPlan: Boolean,
    repackOnlyIds: Set<String>? = null,
    existingPlanOverride: AtlasLayoutPlan? = null,
    checkCancelled: () -> Unit = {},
): AtlasState {
    checkCancelled()
    if (document.scene.meshes.isEmpty()) {
        return AtlasState(mode = mode, config = config, overrides = overrides, plan = document.atlas.plan?.copy(mode = mode, config = config))
    }
    val existingPlan = if (keepExistingPlan) existingPlanOverride ?: document.atlas.plan else null
    val solved = AtlasEngine.solve(
        assets = document.assets,
        meshes = document.scene.meshes,
        config = config,
        mode = mode,
        overrides = overrides,
        existingPlan = existingPlan,
        repackOnlyIds = repackOnlyIds,
        checkCancelled = checkCancelled,
    ).first
    return AtlasState(mode = mode, config = config, overrides = overrides, plan = solved)
}
