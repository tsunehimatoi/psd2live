package io.github.psd2live.ui

import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.render.ArtworkDraw
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.RenderRigSnapshot
import org.umamo.render.eval.DeformedGeometry

internal fun RigPreviewModel.toRenderSnapshot(): RenderRigSnapshot =
    RenderRigSnapshot(atlas.pages.map { it.image }, rig.puppet.drawables)

internal fun ArtworkDrawList.build(
    model: RigPreviewModel,
    geometry: DeformedGeometry,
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
