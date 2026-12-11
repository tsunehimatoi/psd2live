package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.Drawable

/**
 * Fills a single mesh with a solid color and/or strokes its boundary edges directly onto its source layer raster,
 * without rebuilding mesh geometry or spawning overflow layers.
 */
internal object WorkspaceMeshFillStrokeEdits {
    const val OP = "layer_mesh_fill_stroke"

    fun apply(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        request: JsonObject,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        val (drawable, layerId) = resolveTarget(model, targetId(request))
        val layer = document.source.layers.singleOrNull { it.id.raw == layerId && layerId !in document.deletedLayerIds }
            ?: throw IllegalArgumentException("Source layer not found: $layerId")
        require(document.rigEdits.importedCmo3 == null || layer.id.raw.isNotEmpty())

        val options = parseOptions(request)
        work.progress(0.15f, "Rendering mesh solid fill and edge stroke")
        val painted = MeshSolidFillStroke.render(
            model = model,
            layer = layer,
            drawable = drawable,
            options = options,
            canvasWidth = document.source.widthPx,
            canvasHeight = document.source.heightPx,
            checkpoint = work::checkpoint,
        )

        work.progress(0.65f, "Committing painted layer pixels")
        val pixels = PaintPixels(painted.raster, painted.rect ?: LayerCanvasRect.of(painted.bounds))
        val generation = if (document.rigEdits.importedCmo3 != null) document.generationSource ?: document.source
        else RigGenerationSource.pinned(
            document.generationSource,
            document.source,
            layer,
            document.rigEdits,
            WorkspaceSettingsCodec.decode(document.settings).meshTrace,
        )
        val repainted = RasterPaintCommit.paintedSource(model, layer.id.raw, pixels, preserveSourceRaster = false, work::checkpoint)
        work.progress(1f, "Applied mesh solid fill and edge stroke")
        return document.copy(source = repainted.source, generationSource = generation)
    }

    fun targetId(request: JsonObject): String =
        (request["target"]?.jsonPrimitive?.contentOrNull ?: request["layer_id"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Give target or layer_id")).removePrefix("mesh:")

    fun resolveTarget(model: RigPreviewModel, targetId: String): Pair<Drawable, String> {
        val drawable = model.rig.puppet.drawables.firstOrNull {
            it.id.raw == targetId || model.rig.ownLayerIdByDrawableId[it.id.raw] == targetId
        } ?: throw IllegalArgumentException("Mesh not found: $targetId")
        require(drawable.mesh != null) { "Drawable ${drawable.id.raw} has no mesh" }
        val layerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw]
            ?: model.rig.layerIdByDrawableId[drawable.id.raw]
            ?: RasterPaintCommit.sourceLayerFor(model, model.analysis, targetId)?.id?.raw
            ?: throw IllegalArgumentException("Source layer not found for mesh: ${drawable.id.raw}")
        return drawable to layerId
    }

    fun parseOptions(request: JsonObject): MeshFillStrokeOptions {
        val defaults = MeshFillStrokeOptions()
        val fillEnabled = request["fill_enabled"]?.jsonPrimitive?.booleanOrNull ?: defaults.fillEnabled
        val strokeEnabled = request["stroke_enabled"]?.jsonPrimitive?.booleanOrNull ?: defaults.strokeEnabled
        require(fillEnabled || strokeEnabled) { "Enable fill_enabled, stroke_enabled, or both" }

        val fillColor = request["fill_color"]?.let(::parseColor) ?: defaults.fillColor
        val strokeColor = request["stroke_color"]?.let(::parseColor) ?: defaults.strokeColor

        val fillOpacity = request["fill_opacity"]?.jsonPrimitive?.floatOrNull ?: defaults.fillOpacity
        require(fillOpacity.isFinite() && fillOpacity in 0f..1f) { "fill_opacity must be in 0..1" }

        val strokeOpacity = request["stroke_opacity"]?.jsonPrimitive?.floatOrNull ?: defaults.strokeOpacity
        require(strokeOpacity.isFinite() && strokeOpacity in 0f..1f) { "stroke_opacity must be in 0..1" }

        val strokeWidth = request["stroke_width"]?.jsonPrimitive?.floatOrNull ?: defaults.strokeWidth
        require(strokeWidth.isFinite() && strokeWidth in MeshSolidFillStroke.MIN_STROKE_WIDTH..MeshSolidFillStroke.MAX_STROKE_WIDTH) {
            "stroke_width must be in ${MeshSolidFillStroke.MIN_STROKE_WIDTH}..${MeshSolidFillStroke.MAX_STROKE_WIDTH}"
        }

        val placement = request["stroke_placement"]?.jsonPrimitive?.contentOrNull?.let { raw ->
            runCatching { MeshStrokePlacement.valueOf(raw.trim().uppercase()) }.getOrElse {
                throw IllegalArgumentException("stroke_placement must be 'inside' or 'center'")
            }
        } ?: defaults.strokePlacement

        val smoothness = request["smoothness"]?.jsonPrimitive?.floatOrNull ?: defaults.smoothness
        require(smoothness.isFinite() && smoothness in 0f..1f) { "smoothness must be in 0..1" }

        return MeshFillStrokeOptions(
            fillEnabled = fillEnabled,
            fillColor = fillColor,
            fillOpacity = fillOpacity,
            strokeEnabled = strokeEnabled,
            strokeColor = strokeColor,
            strokeWidth = strokeWidth,
            strokeOpacity = strokeOpacity,
            strokePlacement = placement,
            smoothness = smoothness,
        )
    }

    private fun parseColor(element: JsonElement): Int {
        if (element is JsonPrimitive && element.isString) {
            val hex = element.content.trim().removePrefix("#")
            return when (hex.length) {
                6 -> (0xFF shl 24) or hex.toInt(16)
                8 -> {
                    val rgb = hex.substring(0, 6).toInt(16)
                    val a = hex.substring(6, 8).toInt(16)
                    (a shl 24) or rgb
                }
                else -> throw IllegalArgumentException("Color hex must be #RRGGBB or #RRGGBBAA: ${element.content}")
            }
        }
        val arr = element.jsonArray.map { it.jsonPrimitive.int }
        require(arr.size in 3..4 && arr.all { it in 0..255 }) { "Color must be [r, g, b] or [r, g, b, a] in 0..255" }
        val a = if (arr.size == 4) arr[3] else 255
        return (a shl 24) or (arr[0] shl 16) or (arr[1] shl 8) or arr[2]
    }
}
