/** Provides a read-captured render session for layer, context, model, and pad preview views. */
package io.github.psd2live.application

import io.github.psd2live.core.CanvasDensity
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PreviewRenderer
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.project.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.isEffectivelyVisible
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig
import java.awt.AlphaComposite
import java.awt.RenderingHints
import java.awt.image.BufferedImage

/** Pure captured image preparation; the host only stores the resulting observation resource. */
class WorkspaceRenderSession(
    private val read: WorkspaceReadCapture<RigPreviewModel>,
    private val remember: (WorkspaceRenderedView) -> WorkspaceRenderedView,
    visibleLayerIds: Set<String>? = null,
) : WorkspaceImageRenderer {
    private val visibleLayerIds = visibleLayerIds?.toSet()
    private fun capture() = checkNotNull(read.runtime.capture) { "No workspace is loaded" }

    private suspend fun rendered(build: () -> WorkspaceRenderedView) = withContext(Dispatchers.Default) {
        ensureActive()
        val view = build()
        ensureActive()
        remember(view)
    }

    /** [stretched] as in [WorkspaceViewRenderer.isolatedLayer]. */
    private class Art(val layer: SourceLayer, val bounds: Bounds, val stretched: Boolean)

    private fun sourceArt(model: RigPreviewModel, layerId: String): Art? =
        model.analysis.layers.firstOrNull { it.source.id.raw == layerId }?.let { Art(it.source, it.bounds, CanvasDensity.dense(it.source)) }

    /** The art of the mesh [layerId] names, cut out where it lies at [rest]. */
    private fun meshArt(model: RigPreviewModel, layerId: String, rest: () -> Map<String, FloatArray>): Art? {
        val mesh = model.rig.puppet.drawables.firstOrNull { model.rig.ownLayerIdByDrawableId[it.id.raw] == layerId } ?: return null
        val layer = Cmo3ModelImport.meshLayer(model, mesh, layerId, rest())
        return Art(layer, LayerSpace.of(layer).canvasBounds(), stretched = true)
    }

    private fun notFound(layerId: String): Nothing = throw IllegalArgumentException("Layer not found: $layerId")

    override suspend fun renderLayer(layerId: String, background: WorkspaceViewBackground, output: WorkspaceViewOutputSpec): WorkspaceRenderedView {
        val captured = capture()
        val model = captured.model
        return rendered {
            val art = sourceArt(model, layerId) ?: meshArt(model, layerId) { meshesAtRestOnCanvasRig(model.rig.puppet) } ?: notFound(layerId)
            WorkspaceViewRenderer.isolatedLayer(art.layer, model.analysis.source.widthPx, model.analysis.source.heightPx,
                captured.revision, background, output, art.stretched)
        }
    }

    override suspend fun renderContext(layerId: String, objectScale: Float, aspectRatio: Float, background: WorkspaceViewBackground,
                                       output: WorkspaceViewOutputSpec): WorkspaceRenderedView {
        val captured = capture()
        val model = captured.model
        return rendered {
            val art: Art
            val surroundings: BufferedImage
            if (captured.document.layersLieOnCanvas(model)) {
                art = sourceArt(model, layerId) ?: notFound(layerId)
                surroundings = composite(captured)
            } else {
                // Every layer shows where its mesh is, an added image too: both halves of the view have to agree on the place.
                val rest by lazy { meshesAtRestOnCanvasRig(model.rig.puppet) }
                art = meshArt(model, layerId) { rest } ?: sourceArt(model, layerId) ?: notFound(layerId)
                val hidden = ReferencePins.hidden(captured.document.layout.referencePins, model.rig.puppet.parameters) { null }
                surroundings = WorkspaceViewRenderer.restComposite(model, rest, captured.document.defaultRenderLayers(model) - hidden)
            }
            WorkspaceViewRenderer.context(surroundings, art.layer, art.bounds,
                captured.revision, objectScale, aspectRatio, background, output, art.stretched)
        }
    }

    override suspend fun renderModel(request: WorkspaceModelViewRequest): WorkspaceRenderedView {
        val captured = capture()
        val reference = request.reference?.let { view ->
            val set = captured.document.scene.reference ?: throw IllegalArgumentException("No reference image is set; layout_set_reference sets one")
            val item = requireNotNull(captured.document.assets.asset(set.assetId)) { "Reference material not found: ${set.assetId.raw}" }
            ViewReferenceImage(PreviewRenderer.rasterImage(item.raster.width, item.raster.height, item.raster.rgba), set.rect, view.mode,
                view.opacity ?: set.opacity, set.rotation)
        }
        val outlines = request.outlineMaterialIds.map { id ->
            val item = captured.document.assets.asset(id) ?: throw IllegalArgumentException("Material item not found: $id")
            val place = item.defaultPlacement?.takeIf { item.placementWidth == captured.document.source.widthPx && item.placementHeight == captured.document.source.heightPx }
                ?: throw IllegalArgumentException("$id has no place on this canvas to outline; outline drawings and crops")
            ViewOutline(id, PreviewRenderer.rasterImage(item.raster.width, item.raster.height, item.raster.rgba), place)
        }
        return renderModel(captured.model, captured.revision, request.copy(includeLayerIds =
            request.includeLayerIds ?: captured.document.defaultRenderLayers(captured.model, visibleLayerIds)), reference = reference, outlines = outlines,
            referencePins = captured.document.layout.referencePins)
    }

    override suspend fun renderPad(request: WorkspacePadViewRequest): WorkspaceWorkflowResult {
        val captured = capture()
        return withContext(Dispatchers.Default) {
            WorkspacePadSheet.render(captured.model, captured.document, captured.revision, request, visibleLayerIds) { ensureActive() }
        }
    }

    /** Historical and sampled views reuse the same validation and captured resource destination. */
    suspend fun renderModel(model: RigPreviewModel, revision: String, request: WorkspaceModelViewRequest,
                                     worldPositions: Map<io.github.psd2live.rig.model.DrawableId, FloatArray> = emptyMap(),
                                     reference: ViewReferenceImage? = null, outlines: List<ViewOutline> = emptyList(),
                                     referencePins: Map<String, List<io.github.psd2live.project.PinPoint>> = emptyMap()): WorkspaceRenderedView {
        val parameters = model.rig.puppet.parameters.associateBy { it.id.raw }
        val unknown = request.parameters.keys - parameters.keys
        require(unknown.isEmpty()) { "Unknown parameter IDs: ${unknown.sorted().joinToString()}" }
        require(request.parameters.values.all(Float::isFinite)) { "Parameter values must be finite" }
        val applied = parameters.values.associate { it.id.raw to it.default } + request.parameters
        // Reference layers pinned to another keyform stay out of this pose.
        val hiddenReferences = ReferencePins.hidden(referencePins, model.rig.puppet.parameters, applied::get)
        return rendered { WorkspaceViewRenderer.modelComposite(model, revision, applied, requireNotNull(request.includeLayerIds),
            request.annotateLayerIds, request.frame, request.background, request.output,
            request.annotateDeformerIds, request.annotatePathIds, request.annotatePathWidth,
            request.annotatePathHardness, request.annotatePathRadius, request.pointIndices, worldPositions, reference, request.density,
            request.grid, outlines, hiddenReferences) }
    }

    private fun composite(captured: WorkspaceCapture<RigPreviewModel>): BufferedImage {
        val analysis = captured.model.analysis
        val canvas = BufferedImage(analysis.source.widthPx, analysis.source.heightPx, BufferedImage.TYPE_INT_ARGB)
        val graphics = canvas.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            for (classified in analysis.layers) {
                val layer = classified.source
                if (!captured.document.renderLayerVisible(layer, captured.model) || layer.opacity <= 0f) continue
                graphics.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, layer.opacity.coerceIn(0f, 1f))
                PreviewRenderer.drawLayer(graphics, layer)
            }
        } finally { graphics.dispose() }
        return canvas
    }
}

private fun WorkspaceDocument.setLayerVisibility(id: String): Boolean? =
    layerVisibility[id] ?: id.takeIf { it.endsWith(":l") || it.endsWith(":r") }?.let { layerVisibility[it.dropLast(2)] }

private fun WorkspaceDocument.renderLayerVisible(layer: SourceLayer, model: RigPreviewModel): Boolean =
    setLayerVisibility(layer.id.raw) ?: model.analysis.source.isEffectivelyVisible(layer)

/**
 * Whether the source layers of [model], laid on the canvas, make its picture. Those of an imported model do not: its meshes
 * have no layer, and its atlas pages are layers that no mesh shows as a whole and that lie nowhere on the canvas.
 */
private fun WorkspaceDocument.layersLieOnCanvas(model: RigPreviewModel): Boolean {
    val drawn = model.rig.layerIdByDrawableId.values.toHashSet()
    return model.canvasLayersWithoutSource().isEmpty() && model.analysis.layers.map { it.source.id.raw }
        .none { it !in drawn && assetOfLayer(it)?.origin == AssetOrigin.CMO3_LAYER }
}

/** The layers the document itself shows, whatever a canvas hides. */
fun WorkspaceDocument.renderVisibleLayers(model: RigPreviewModel): Set<String> =
    model.analysis.layers.filter { renderLayerVisible(it.source, model) }.mapTo(HashSet()) { it.source.id.raw } +
        model.canvasLayersWithoutSource().filter { setLayerVisibility(it.id) ?: it.sourceVisible }.map { it.id }

/**
 * What a render of [model] draws when its request names no layers: those the [canvas] shows, or without one those of
 * [renderVisibleLayers]. A layer with no mesh, as the atlas pages of an imported model are, has nothing to draw.
 */
fun WorkspaceDocument.defaultRenderLayers(model: RigPreviewModel, canvas: Set<String>? = null): Set<String> {
    val drawn = model.rig.layerIdByDrawableId.values.toHashSet()
    return (canvas ?: renderVisibleLayers(model)).filterTo(HashSet()) { it in drawn }
}
