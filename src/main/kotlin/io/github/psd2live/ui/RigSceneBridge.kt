/** Adapters building render snapshots, direct-asset bindings, and artwork draw plans. */
package io.github.psd2live.ui

import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.render.ArtworkDraw
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.ArtworkPlan
import io.github.psd2live.render.RenderRigSnapshot
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.visibleDrawableIds
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.util.IdentityHashMap
import java.util.WeakHashMap

internal fun RigPreviewModel.toRenderSnapshot(): RenderRigSnapshot =
    RenderRigSnapshot(atlas.pages.map { it.image }, rig.puppet.drawables)

/**
 * GPU-native direct-asset rendering binding ("从素材直接渲染"):
 * maps every ArtMesh directly to its authoritative resident [LayerRaster] premultiplied [BufferedImage]
 * (cached weakly by RGBA array identity so VRAM textures stay resident across rebuilds with zero re-uploads)
 * and projects UVs into normalized `[0..1]` asset coordinates so D3D12/Metal/OpenGL renders directly from
 * source assets without dropping back to CPU Skia rasterization.
 */
internal class DirectSourceRenderBinding(
    val snapshot: RenderRigSnapshot,
    val pageByDrawableId: Map<String, Int>,
)

internal object DirectSourceImageCache {
    private val cache = WeakHashMap<ByteArray, BufferedImage>()

    @Synchronized
    fun getOrCreate(raster: LayerRaster): BufferedImage {
        cache[raster.rgba]?.let { return it }
        val w = raster.width
        val h = raster.height
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB_PRE)
        val dst = (image.raster.dataBuffer as DataBufferInt).data
        val src = raster.rgba
        val count = w * h
        var o = 0
        for (i in 0 until count) {
            val r = src[o].toInt() and 0xFF
            val g = src[o + 1].toInt() and 0xFF
            val b = src[o + 2].toInt() and 0xFF
            val a = src[o + 3].toInt() and 0xFF
            o += 4
            dst[i] = when (a) {
                0 -> 0
                255 -> (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                else -> {
                    val pr = (r * a + 127) / 255
                    val pg = (g * a + 127) / 255
                    val pb = (b * a + 127) / 255
                    (a shl 24) or (pr shl 16) or (pg shl 8) or pb
                }
            }
        }
        cache[raster.rgba] = image
        return image
    }
}

internal fun RigPreviewModel.toDirectSourceRenderBinding(): DirectSourceRenderBinding {
    val pages = ArrayList<BufferedImage>(atlas.pages.size + analysis.layers.size)
    // Keep atlas pages at indices 0..atlas.pages.lastIndex for fallback drawables (e.g. external atlases)
    // and to keep atlas VRAM textures warm when toggling between Atlas and Direct Asset modes.
    for (p in atlas.pages) pages += p.image
    val rastersByLayerId = HashMap<String, LayerRaster>(analysis.layers.size * 2)
    for (layer in analysis.layers) {
        rastersByLayerId[layer.source.id.raw] = layer.source.textureLayer.raster
    }
    val pageByRgba = IdentityHashMap<ByteArray, Int>()
    val drawables = rig.puppet.drawables
    val directDrawables = ArrayList<Drawable>(drawables.size)
    val directPageByDrawableId = HashMap<String, Int>(drawables.size * 2)
    for (drawable in drawables) {
        val mesh = drawable.mesh
        val atlasPageIdx = rig.pageByDrawableId[drawable.id.raw] ?: drawable.texturePage
        val layerId = rig.layerIdByDrawableId[drawable.id.raw]
        val placement = layerId?.let(atlas.placementByLayerId::get)
            ?.takeIf { it.page == atlasPageIdx && it.scaleX > 0f && it.scaleY > 0f }
        val raster = layerId?.let(rastersByLayerId::get)?.takeIf { it.width > 0 && it.height > 0 }
        val atlasPage = atlas.pages.getOrNull(atlasPageIdx)
        if (mesh != null && placement != null && raster != null && atlasPage != null) {
            val directPage = pageByRgba.getOrPut(raster.rgba) {
                val idx = pages.size
                pages += DirectSourceImageCache.getOrCreate(raster)
                idx
            }
            val pageW = atlasPage.width.toFloat()
            val pageH = atlasPage.height.toFloat()
            val invW = 1f / raster.width.toFloat()
            val invH = 1f / raster.height.toFloat()
            val srcUvs = mesh.uvs
            val directUvs = FloatArray(srcUvs.size)
            var i = 0
            while (i + 1 < srcUvs.size) {
                val pt = placement.toRaster(srcUvs[i] * pageW, srcUvs[i + 1] * pageH)
                directUvs[i] = pt[0] * invW
                directUvs[i + 1] = pt[1] * invH
                i += 2
            }
            directPageByDrawableId[drawable.id.raw] = directPage
            directDrawables += drawable.copy(
                texturePage = directPage,
                mesh = DrawableMesh(mesh.positions, directUvs, mesh.indices, mesh.meshing),
            )
        } else {
            directPageByDrawableId[drawable.id.raw] = atlasPageIdx
            directDrawables += drawable
        }
    }
    return DirectSourceRenderBinding(
        snapshot = RenderRigSnapshot(pages, directDrawables),
        pageByDrawableId = directPageByDrawableId,
    )
}

internal fun ArtworkDrawList.build(
    model: RigPreviewModel,
    geometry: RigDeformedGeometry,
    options: ArtworkOptions,
    pageByDrawableIdOverride: Map<String, Int>? = null,
): List<ArtworkDraw> {
    val shownByModel by lazy(LazyThreadSafetyMode.NONE) { model.rig.puppet.visibleDrawableIds() }
    return build(
        allDrawables = model.rig.puppet.drawables,
        layerIdByDrawableId = model.rig.layerIdByDrawableId,
        pageByDrawableId = pageByDrawableIdOverride ?: model.rig.pageByDrawableId,
        referenceLayerIds = model.referenceLayerIds,
        displayOrder = { RigCanvasSupport.displayOrder(model, it, geometry, options.drawOrderOverrides) },
        geometry = geometry,
        options = options,
        modelShows = { it.id in shownByModel },
    )
}

internal fun ArtworkDrawList.buildPlan(
    model: RigPreviewModel,
    geometry: RigDeformedGeometry,
    options: ArtworkOptions,
    pageByDrawableIdOverride: Map<String, Int>? = null,
): ArtworkPlan {
    val pages = pageByDrawableIdOverride ?: model.rig.pageByDrawableId
    val draws = build(model, geometry, options, pages)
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
    val nodes = buildNodes(plan, puppet.drawables, pages, geometry, draws)
    // Without nodes the renderer would draw the list flat, as for a model without groups.
    return if (nodes.isEmpty()) ArtworkPlan.EMPTY else ArtworkPlan(draws, nodes)
}
