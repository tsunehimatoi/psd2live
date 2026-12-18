package io.github.psd2live.ui

import io.github.psd2live.core.RigInformationOverlay
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.ui.state.PSD2LiveState

/**
 * Guide visibility is derived from the receiving mode's session, never from an editor instance.
 * By default (`showAllDeformers == false`), only the active hierarchy chain (selected part/deformer + its
 * ancestor deformers) is shown so the canvas stays uncluttered; toggling "Show all deformers" restores all guides.
 */
internal fun visibleCanvasGuideIds(preview: RigPreviewModel, state: PSD2LiveState, warp: Boolean): Set<String> {
    val puppet = preview.rig.puppet
    val deformers = puppet.deformers
    val ids = deformers.filter {
        if (warp) it is Deformer.Warp else it is Deformer.Rotation
    }.map { it.id.raw }.toSet()
    if (ids.isEmpty() || !(if (warp) state.showWarp else state.showRotation)) {
        return emptySet()
    }

    val selectedDeformer = state.selectedDeformerId
    val selectedLayers = when {
        state.selectedLayerIds.isNotEmpty() -> state.selectedLayerIds
        state.selectedLayerId != null -> setOf(state.selectedLayerId)
        else -> emptySet()
    }

    val base: Set<String> = when {
        state.showAllDeformers && !state.filterSelectedOnly -> ids
        selectedDeformer != null || selectedLayers.isNotEmpty() -> {
            val selectedDrawableIds = if (selectedLayers.isEmpty()) emptySet() else {
                puppet.drawables.mapNotNullTo(HashSet()) { d ->
                    val layerId = preview.rig.ownLayerIdByDrawableId[d.id.raw]
                        ?: preview.rig.layerIdByDrawableId[d.id.raw]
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
    return (if (hovered != null) base + hovered else base)
        .filterTo(mutableSetOf()) { state.isDeformerVisible(it) }
}
