/** Resolves the meshes no source layer stands for, as those of an imported model, and the art each of them shows. */
package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig

private fun RigPreviewModel.meshOfLayer(layerId: String): Drawable? = rig.puppet.drawables.firstOrNull { rig.ownLayerIdByDrawableId[it.id.raw] == layerId }

/** The mesh a canvas names [layerId] with no source layer of that name: its art is a part of an atlas page. */
fun RigPreviewModel.meshWithoutSource(layerId: String): Drawable? =
    if (analysis.layers.any { it.source.id.raw == layerId }) null else meshOfLayer(layerId)

/** The art of the mesh [layerId] names as a layer, cut out of its atlas page where the mesh lies at [rest]. */
fun RigPreviewModel.meshArt(layerId: String, rest: () -> Map<String, FloatArray> = { meshesAtRestOnCanvasRig(rig.puppet) }): SourceLayer? =
    meshOfLayer(layerId)?.let { Cmo3ModelImport.meshLayer(this, it, layerId, rest()) }
