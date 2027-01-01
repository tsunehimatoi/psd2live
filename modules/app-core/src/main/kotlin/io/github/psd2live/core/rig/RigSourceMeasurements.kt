/** Computes mesh-framed bounds, centroids, and default mesh settings shared by rig generation and binding capture. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import kotlin.math.max

/** Mesh footprints shared by the generator and source-aware binding capture. */
object RigSourceMeasurements {
	val faceTags = setOf(
		SemanticTag.FACE,
		SemanticTag.FACE_DETAIL,
		SemanticTag.IRIDES,
		SemanticTag.EYEBROW,
		SemanticTag.EYEWHITE,
		SemanticTag.EYELASH,
		SemanticTag.EYE_CLOSE,
		SemanticTag.EYEWEAR,
		SemanticTag.EARS,
		SemanticTag.EARWEAR,
		SemanticTag.NOSE,
		SemanticTag.MOUTH,
		SemanticTag.MOUTH_OPEN,
		SemanticTag.MOUTH_CLOSE,
		SemanticTag.TOOTH_T,
		SemanticTag.TOOTH_B,
		SemanticTag.TONGUE,
	)

	/** Use the same generated triangles that will render the texture to place automatic deformers. */
	fun meshFramedAnalysis(
		analysis: PipelineAnalysis,
		config: PipelineConfig,
		meshCache: PreviewMeshCache?,
		resolution: PrimitiveResolution = PrimitiveResolution.Inactive,
	): PipelineAnalysis {
        // Binding modules share the same source geometry. Key by the actual meshing inputs,
        // rather than the complete recipe which also contains unrelated motion/physics choices.
        val stages = meshCache?.stages?.takeIf { RigStageCache.enabled }
        if (stages != null && analysis.calibration == null) {
            val key = listOf(analysis.source, analysis.layers, analysis.anchors, analysis.warnings,
                config.meshTrace, config.meshAlphaCoverage, MeshResolution.unitScale(config, analysis.source),
                config.alphaThreshold, emptyMap<String, Any>(), resolution.partByLayer,
                analysis.layers.map { meshSettings(it, config).first })
            return stages.get("framed analysis", 64, key) {
                framedAnalysis(analysis, config, meshCache, resolution)
            }
        }
        return framedAnalysis(analysis, config, meshCache, resolution)
    }

    private fun framedAnalysis(analysis: PipelineAnalysis, config: PipelineConfig, meshCache: PreviewMeshCache?,
                               resolution: PrimitiveResolution): PipelineAnalysis {
		val layers = framedLayers(analysis.layers, analysis, config, meshCache, resolution)
		val calibration = analysis.calibration?.let { meshFramedAnalysis(it, config, meshCache) }
		return analysis.copy(
			layers = layers,
			anchors = calibration?.anchors ?: if (layers.none { it.opaquePixels > 0 }) analysis.anchors else CharacterAnalyzer.anchorsFor(layers),
			calibration = calibration,
		)
	}

	/** [layers] with their mesh footprints as bounds and centroid; a version 2 part's footprint is its pinned mesh. */
	fun framedLayers(
		layers: List<ClassifiedLayer>, analysis: PipelineAnalysis, config: PipelineConfig, meshCache: PreviewMeshCache?,
		resolution: PrimitiveResolution,
	): List<ClassifiedLayer> {
		val unitScale = MeshResolution.unitScale(config, analysis.source)
		// Generate the layers' meshes side by side first; the footprints below, and the mesh stage, read them cached.
		meshCache?.prefetch(layers.mapNotNull { layer ->
			if (resolution.partByLayer[layer.source.id.raw] != null || layer.opaquePixels <= 0 ||
				layer.semantic.tag in setOf(SemanticTag.TOOTH_T, SemanticTag.TOOTH_B)) null
			else MeshResolution.input(layer.source, config.meshTrace, unitScale, config.alphaCoverageFor(layer.source.id.raw)) to meshSettings(layer, config).first
		}, config.alphaThreshold)
		return layers.map { layer ->
			val pinned = resolution.partByLayer[layer.source.id.raw]
			val footprint = (if (pinned != null) pinnedFootprint(pinned) else meshFootprint(layer, config, meshCache, unitScale, layers.size)) ?: return@map layer
			layer.copy(
				bounds = footprint.bounds,
				centroidX = footprint.centerX,
				centroidY = footprint.centerY,
			)
		}
	}

	/** The footprint of a part's recorded mesh: the canvas positions its triangles cover, centred on their area. */
	private fun pinnedFootprint(part: ResolvedPart): MeshFootprint? {
		if (part.triangles.isEmpty()) return null
		val p = part.positions
		var left = Float.POSITIVE_INFINITY; var top = Float.POSITIVE_INFINITY
		var right = Float.NEGATIVE_INFINITY; var bottom = Float.NEGATIVE_INFINITY
		for (vertex in part.triangles) {
			left = minOf(left, p[vertex * 2]); top = minOf(top, p[vertex * 2 + 1])
			right = maxOf(right, p[vertex * 2]); bottom = maxOf(bottom, p[vertex * 2 + 1])
		}
		val bounds = Bounds(left, top, right, bottom)
		var area = 0.0; var weightedX = 0.0; var weightedY = 0.0
		for (offset in part.triangles.indices step 3) {
			val a = part.triangles[offset] * 2; val b = part.triangles[offset + 1] * 2; val c = part.triangles[offset + 2] * 2
			val ax = (p[a] - left).toDouble(); val ay = (p[a + 1] - top).toDouble()
			val bx = (p[b] - left).toDouble(); val by = (p[b + 1] - top).toDouble()
			val cx = (p[c] - left).toDouble(); val cy = (p[c + 1] - top).toDouble()
			val triangle = kotlin.math.abs((bx - ax) * (cy - ay) - (by - ay) * (cx - ax))
			area += triangle
			weightedX += triangle * (ax + bx + cx) / 3.0
			weightedY += triangle * (ay + by + cy) / 3.0
		}
		return if (area > 1e-10) MeshFootprint(bounds, (left + weightedX / area).toFloat(), (top + weightedY / area).toFloat())
		else MeshFootprint(bounds, bounds.centerX, bounds.centerY)
	}

	private data class MeshFootprint(val bounds: Bounds, val centerX: Float, val centerY: Float)

	private fun meshFootprint(
		layer: ClassifiedLayer, config: PipelineConfig, meshCache: PreviewMeshCache?, unitScale: Float,
		layerCount: Int = 512,
	): MeshFootprint? {
		if (layer.opaquePixels <= 0) return null
		val source = layer.source
		val width = source.raster.width
		val height = source.raster.height
		if (width <= 0 || height <= 0) return null
		fun rectangle(): MeshFootprint {
			val bounds = Bounds(source.bounds.left.toFloat(), source.bounds.top.toFloat(),
				(source.bounds.left + width).toFloat(), (source.bounds.top + height).toFloat())
			return MeshFootprint(bounds, bounds.centerX, bounds.centerY)
		}
		// Tooth art deliberately uses a rectangular mesh so its mouth mask can reveal every tooth.
		if (layer.semantic.tag in setOf(SemanticTag.TOOTH_T, SemanticTag.TOOTH_B)) {
			return rectangle()
		}
		val (settings, _) = meshSettings(layer, config)
		val threshold = config.alphaThresholdFor(source.id.raw)
		val input = MeshResolution.input(source, config.meshTrace, unitScale, config.alphaCoverageFor(source.id.raw))
		fun generate() = adaptiveFootprint(MeshResolution.mesh(input, threshold, settings, meshCache), source, ::rectangle)
		val stages = meshCache?.stages?.takeIf { RigStageCache.enabled } ?: return generate()
		val key = FootprintKey(width, height, input.key, source.bounds.left, source.bounds.top,
			threshold, settings, unitScale)
		return stages.get(RigStageCache.FOOTPRINT, maxOf(512, layerCount + 128), key) { Footprint(generate()) }.value
	}

	/** A layer's mesh footprint inputs: its pixels, where they sit, and the mesh settings and scale they mesh at. */
	private data class FootprintKey(val width: Int, val height: Int, val input: List<Any>, val left: Int, val top: Int,
	                                val alphaThreshold: Int, val settings: MeshSettings, val unitScale: Float)

	/** A kept footprint, null for a layer whose mesh has no triangles. */
	private class Footprint(val value: MeshFootprint?)

	private fun adaptiveFootprint(adaptive: AdaptiveMeshGenerator.Result?, source: io.github.psd2live.document.art.SourceLayer,
	                              rectangle: () -> MeshFootprint): MeshFootprint? {
		// The renderer falls back to a rectangular mesh when adaptive triangulation fails.
		if (adaptive == null) return rectangle()
		if (adaptive.indices.isEmpty()) return null
		var left = Float.POSITIVE_INFINITY
		var top = Float.POSITIVE_INFINITY
		var right = Float.NEGATIVE_INFINITY
		var bottom = Float.NEGATIVE_INFINITY
		for (vertex in adaptive.indices) {
			val x = adaptive.positions[vertex * 2] + source.bounds.left
			val y = adaptive.positions[vertex * 2 + 1] + source.bounds.top
			left = minOf(left, x); top = minOf(top, y)
			right = maxOf(right, x); bottom = maxOf(bottom, y)
		}
		val bounds = Bounds(left, top, right, bottom)
		var area = 0.0
		var weightedX = 0.0
		var weightedY = 0.0
		for (offset in adaptive.indices.indices step 3) {
			val a = adaptive.indices[offset] * 2
			val b = adaptive.indices[offset + 1] * 2
			val c = adaptive.indices[offset + 2] * 2
			val ax = adaptive.positions[a].toDouble(); val ay = adaptive.positions[a + 1].toDouble()
			val bx = adaptive.positions[b].toDouble(); val by = adaptive.positions[b + 1].toDouble()
			val cx = adaptive.positions[c].toDouble(); val cy = adaptive.positions[c + 1].toDouble()
			val triangleArea = kotlin.math.abs((bx - ax) * (cy - ay) - (by - ay) * (cx - ax))
			area += triangleArea
			weightedX += triangleArea * (ax + bx + cx) / 3.0
			weightedY += triangleArea * (ay + by + cy) / 3.0
		}
		return if (area > 1e-10) MeshFootprint(bounds,
			(source.bounds.left + weightedX / area).toFloat(),
			(source.bounds.top + weightedY / area).toFloat())
		else MeshFootprint(bounds, bounds.centerX, bounds.centerY)
	}

	fun meshSettings(layer: ClassifiedLayer, config: PipelineConfig): Pair<MeshSettings, Float> {
		val override = config.meshOverrides[layer.source.id.raw]
		val base = config.defaultMeshSettings(layer.semantic.tag)
		val mouthNoMargin = config.mouthOutlineEnabled && !config.meshOnly &&
			layer.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) && layer.semantic.role == null
		val outerMargin = if (mouthNoMargin) 0f else override?.outerMargin ?: base.outerMargin
		val edgeMode = override?.edgeMode ?: base.edgeMode
		val edgeWidth = override?.edgeWidth ?: base.edgeWidth
		// Fitted lids bend the lashes, white and closed line along their length into arcs; keep defaults
		// independent of generateDeformers / meshOnly so source capture and native builds share identical topology.
		val fittedLid = config.recipe.base("eye") === io.github.psd2live.document.settings.RigModules.EYE_FITTED &&
			layer.semantic.tag in setOf(SemanticTag.EYELASH, SemanticTag.EYEWHITE, SemanticTag.EYE_CLOSE) ||
			config.recipe.base("brow") === io.github.psd2live.document.settings.RigModules.BROW_FITTED && layer.semantic.tag == SemanticTag.EYEBROW ||
			config.recipe.base("mouth") === io.github.psd2live.document.settings.RigModules.MOUTH_FITTED &&
				layer.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN, SemanticTag.MOUTH_CLOSE, SemanticTag.TONGUE, SemanticTag.TOOTH_T, SemanticTag.TOOTH_B)
		val defaultSpacing = if (fittedLid) max(4f, base.maxEdgeDistance / 1.5f) else base.maxEdgeDistance
		val defaultInterior = if (fittedLid) max(20f, base.interiorDensity / 2f) else base.interiorDensity
		val effectiveSpacing = override?.maxEdgeDistance ?: defaultSpacing
		val effectiveInteriorDensity = override?.interiorDensity ?: defaultInterior
		val settings = MeshSettings(
			outerMargin = outerMargin,
			edgeMode = edgeMode,
			edgeWidth = edgeWidth,
			maxEdgeDistance = effectiveSpacing,
			interiorDensity = effectiveInteriorDensity,
			fillAlgorithm = override?.fillAlgorithm ?: base.fillAlgorithm,
			suppressBoundaryDiagonals = override?.suppressBoundaryDiagonals ?: base.suppressBoundaryDiagonals,
			fillParameters = override?.fillParameters ?: base.fillParameters,
			wrap = override?.wrap ?: base.wrap,
			alphaCoverage = override?.alphaCoverage,
			alphaThreshold = override?.alphaThreshold,
		)
		return settings to effectiveSpacing
	}

}
