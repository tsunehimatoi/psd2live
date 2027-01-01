/** Applies explicit draw-order overrides to a [BuiltRig]'s drawables and surface slices. */
package io.github.psd2live.core

import io.github.psd2live.rig.model.*

/** The ruler's explicit layer order wins over evaluated keys until the override is reset. */
fun BuiltRig.withDrawOrderOverrides(overrides: Map<String, Float>): BuiltRig {
    if (overrides.isEmpty()) return this
    var changed = false
    val drawables = puppet.drawables.map { drawable ->
        // A pasted copy keeps its own order: its original's layer key is not its own ([BuiltRig.ownLayerIdByDrawableId]).
        val order = overrides[ownLayerIdByDrawableId[drawable.id.raw]] ?: overrides[drawable.id.raw] ?: return@map drawable
        require(order.isFinite() && order in 0f..1000f) { "Draw order must be within 0..1000" }
        changed = true
        drawable.copy(drawOrder = order,
            channelGrids = ChannelGrids(drawable.channelGrids.gridsByChannel - FormChannel.DRAW_ORDER),
            blendShapes = drawable.blendShapes.map { binding -> binding.copy(forms = binding.forms.map { form ->
                form?.let { MeshForm(it.positionDeltas, order, it.opacity, it.multiplyColor, it.screenColor) }
            }) })
    }
    val slices = puppet.surfaceSlices.map { slice ->
        val order = overrides[ownLayerIdByDrawableId[slice.id.raw]] ?: overrides[slice.id.raw] ?: return@map slice
        require(order.isFinite() && order in 0f..1000f) { "Draw order must be within 0..1000" }
        changed = true
        slice.copy(drawOrder = order, channelGrids = ChannelGrids(slice.channelGrids.gridsByChannel - FormChannel.DRAW_ORDER))
    }
    return if (!changed) this else copy(puppet = puppet.copy(drawables = drawables, surfaceSlices = slices).withDerivedRenderRoot())
}
