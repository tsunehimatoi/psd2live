package io.github.psd2live.ui

import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.render.ArtworkDraw
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.ArtworkPlan
import io.github.psd2live.render.RenderRigSnapshot
import io.github.psd2live.rig.model.RigDeformedGeometry

internal fun RigPreviewModel.toRenderSnapshot(): RenderRigSnapshot =
    RenderRigSnapshot(atlas.pages.map { it.image }, rig.puppet.drawables)

internal fun ArtworkDrawList.build(
    model: RigPreviewModel,
    geometry: RigDeformedGeometry,
    options: ArtworkOptions,
): List<ArtworkDraw> = build(
    allDrawables = model.rig.puppet.drawables,
    layerIdByDrawableId = model.rig.layerIdByDrawableId,
    pageByDrawableId = model.rig.pageByDrawableId,
    referenceLayerIds = model.referenceLayerIds,
    displayOrder = { RigCanvasSupport.displayOrder(model, it, geometry, options.drawOrderOverrides) },
    geometry = geometry,
    options = options,
)

internal fun ArtworkDrawList.buildPlan(
    model: RigPreviewModel,
    geometry: RigDeformedGeometry,
    options: ArtworkOptions,
): ArtworkPlan {
    val draws = build(model, geometry, options)
    val puppet = model.rig.puppet
    if (draws.isEmpty() || !RigCanvasSupport.hasRenderGroups(puppet)) {
        return ArtworkPlan(draws, emptyList())
    }
    val order = if (options.drawOrderOverrides.isEmpty()) {
        geometry.drawOrder
    } else {
        puppet.drawables.associate {
            it.id to RigCanvasSupport.displayOrder(model, it, geometry, options.drawOrderOverrides)
        }
    }
    val plan = RigCanvasSupport.groupedRenderPlan(puppet, geometry, order)
    val nodes = buildNodes(plan, puppet.drawables, model.rig.pageByDrawableId, geometry, draws)
    return ArtworkPlan(draws, nodes)
}
