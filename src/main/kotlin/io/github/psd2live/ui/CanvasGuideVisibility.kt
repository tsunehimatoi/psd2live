/**
 * Computes and caches visible warp/rotation deformer guide IDs from the current selection and overlay flags.
 */
package io.github.psd2live.ui

import io.github.psd2live.core.RigInformationOverlay
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.ui.state.PSD2LiveState

private class GuideVisibilityCacheEntry(
    val preview: RigPreviewModel,
    val selectedLayerId: String?,
    val selectedLayerIds: Set<String>,
    val selectedDeformerId: String?,
    val hoveredDeformerId: String?,
    val showFlag: Boolean,
    val showAllDeformers: Boolean,
    val filterSelectedOnly: Boolean,
    val hierarchyParentOverrides: Map<String, String?>,
    val deformerVisibility: Map<String, Boolean>,
    val result: Set<String>,
)

@Volatile private var cachedWarpGuideEntry: GuideVisibilityCacheEntry? = null
@Volatile private var cachedRotationGuideEntry: GuideVisibilityCacheEntry? = null

/**
 * Guide visibility is derived from the receiving mode's session, never from an editor instance.
 * By default (`showAllDeformers == false`), only the active hierarchy chain (selected part/deformer + its
 * ancestor deformers) is shown so the canvas stays uncluttered; toggling "Show all deformers" restores all guides.
 */
internal fun visibleCanvasGuideIds(preview: RigPreviewModel, state: PSD2LiveState, warp: Boolean): Set<String> {
    val showFlag = if (warp) state.showWarp else state.showRotation
    if (!showFlag) return emptySet()
    val cached = if (warp) cachedWarpGuideEntry else cachedRotationGuideEntry
    if (cached != null &&
        cached.preview === preview &&
        cached.showFlag == showFlag &&
        cached.selectedLayerId == state.selectedLayerId &&
        cached.selectedLayerIds === state.selectedLayerIds &&
        cached.selectedDeformerId == state.selectedDeformerId &&
        cached.hoveredDeformerId == state.hoveredDeformerId &&
        cached.showAllDeformers == state.showAllDeformers &&
        cached.filterSelectedOnly == state.filterSelectedOnly &&
        cached.hierarchyParentOverrides === state.hierarchyParentOverrides &&
        cached.deformerVisibility === state.deformerVisibility
    ) {
        return cached.result
    }

    val puppet = preview.rig.puppet
    val deformers = puppet.deformers
    val ids = HashSet<String>(deformers.size)
    for (i in deformers.indices) {
        val d = deformers[i]
        if (if (warp) d is Deformer.Warp else d is Deformer.Rotation) ids.add(d.id.raw)
    }
    if (ids.isEmpty()) {
        val entry = GuideVisibilityCacheEntry(
            preview, state.selectedLayerId, state.selectedLayerIds, state.selectedDeformerId, state.hoveredDeformerId,
            showFlag, state.showAllDeformers, state.filterSelectedOnly, state.hierarchyParentOverrides, state.deformerVisibility,
            emptySet(),
        )
        if (warp) cachedWarpGuideEntry = entry else cachedRotationGuideEntry = entry
        return emptySet()
    }

    val selectedDeformer = state.selectedDeformerId
    val selectedLayers = when {
        state.selectedLayerIds.isNotEmpty() -> state.selectedLayerIds
        state.selectedLayerId != null -> setOf(state.selectedLayerId)
        else -> emptySet()
    }

    val ownByDrawable = preview.rig.ownLayerIdByDrawableId
    val layerByDrawable = preview.rig.layerIdByDrawableId
    val base: Set<String> = when {
        state.showAllDeformers && !state.filterSelectedOnly -> ids
        selectedDeformer != null || selectedLayers.isNotEmpty() -> {
            val selectedDrawableIds = if (selectedLayers.isEmpty()) emptySet() else {
                puppet.drawables.mapNotNullTo(HashSet()) { d ->
                    val layerId = ownByDrawable[d.id.raw]
                        ?: layerByDrawable[d.id.raw]
                        ?: d.id.raw
                    if (layerId in selectedLayers) d.id.raw else null
                }
            }
            val chain = RigInformationOverlay.activeHierarchyDeformerIds(
                model = puppet,
                selectedDeformerId = selectedDeformer,
                selectedDrawableIds = selectedDrawableIds,
                parentOverrides = state.hierarchyParentOverrides,
                layerParentDeformers = selectedLayers.mapNotNull { state.hierarchyParentOverrides[it] }.toSet(),
            )
            chain.filterTo(mutableSetOf()) { it in ids }
        }
        !state.filterSelectedOnly -> {
            // Nothing selected: expose top-level/selectable deformers as subtle outer outlines
            // so users can see and click deformers directly without picking an ArtMesh first.
            val topLevel = deformers.mapNotNullTo(LinkedHashSet()) { d ->
                if (d.id.raw !in ids) return@mapNotNullTo null
                val parent = if (d.id.raw in state.hierarchyParentOverrides) {
                    state.hierarchyParentOverrides[d.id.raw]
                } else {
                    d.parent?.raw
                }
                if (parent == null || parent !in ids) d.id.raw else null
            }
            topLevel.ifEmpty { ids }
        }
        else -> emptySet()
    }
    val hovered = state.hoveredDeformerId?.takeIf { it in ids }
    val result = (if (hovered != null) base + hovered else base)
        .filterTo(mutableSetOf()) { state.isDeformerVisible(it) }
    val entry = GuideVisibilityCacheEntry(
        preview, state.selectedLayerId, state.selectedLayerIds, state.selectedDeformerId, state.hoveredDeformerId,
        showFlag, state.showAllDeformers, state.filterSelectedOnly, state.hierarchyParentOverrides, state.deformerVisibility,
        result,
    )
    if (warp) cachedWarpGuideEntry = entry else cachedRotationGuideEntry = entry
    return result
}
