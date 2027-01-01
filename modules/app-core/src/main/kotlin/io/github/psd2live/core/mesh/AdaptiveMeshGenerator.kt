/** Generates adaptive structural PSLG ArtMeshes at working resolution with unit scaling. */
package io.github.psd2live.core

import io.github.psd2live.core.mesh.StreamlineMesher
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshFillParameters
import io.github.psd2live.document.MeshSettings
import kotlin.math.max
import kotlin.math.min

/**
 * Structural PSLG mesh: semantic silhouette loops and internal strokes drive a constrained triangulation.
 * Multi-layer rows, margins, wrap, alpha threshold and the fill settings are honoured on top of the extracted
 * planar straight-line graph; outer rings and holes share the same material-side winding.
 */
object AdaptiveMeshGenerator {
	data class Result(
		/** Raster-local x/y pairs, in source pixels. */
		val positions: FloatArray,
		val indices: IntArray,
		/** Global vertex indices for tests/integrity checks; closure is implicit. */
		val boundaryLoops: List<IntArray>,
		/** The original contour row in three-layer mode. */
		val middleLoops: List<IntArray> = emptyList(),
		/** The innermost envelope row, constrained to the interior triangulation. */
		val innerLoops: List<IntArray> = emptyList(),
		/** Open, longitudinal paths for narrow ribbon meshes (not boundary loops). */
		val spinePaths: List<IntArray> = emptyList(),
		/** Vertex-index pairs (u0, v0, u1, v1, ...) of true interior structure lines (material creases & medial spines). */
		val structureEdges: IntArray = IntArray(0),
		/** Vertex-index pairs (u0, v0, u1, v1, ...) of multi-layer edge-band rows and their cross-connecting links (DOUBLE / TRIPLE). */
		val edgeBandEdges: IntArray = IntArray(0),
	)

	/** [spacing] controls the edge guides; [interiorSpacing] controls the interior fill.
	 * Lengths are in mesh units, [unitScale] source pixels each (see [MeshResolution]); the structure is traced
	 * at [detail] working pixels per mesh unit ([MeshResolution.detail]).
	 */
	fun generate(
		width: Int,
		height: Int,
		rgba: ByteArray,
		alphaThreshold: Int,
		settings: MeshSettings,
		unitScale: Float = 1f,
		detail: Float = 1f,
		coverAllAlpha: Boolean = false,
	): Result? = generate(
		width = width,
		height = height,
		rgba = rgba,
		alphaThreshold = alphaThreshold,
		spacing = settings.maxEdgeDistance,
		interiorSpacing = settings.interiorDensity,
		outerMargin = settings.outerMargin,
		edgeMode = settings.edgeMode,
		edgeWidth = settings.edgeWidth,
		fillAlgorithm = settings.fillAlgorithm,
		suppressBoundaryDiagonals = settings.suppressBoundaryDiagonals,
		fillParameters = settings.fillParameters,
		unitScale = unitScale,
		detail = detail,
		wrap = settings.wrap,
		coverAllAlpha = coverAllAlpha,
	)

	fun generate(
		width: Int,
		height: Int,
		rgba: ByteArray,
		alphaThreshold: Int,
		spacing: Float,
		interiorSpacing: Float = spacing * 1.35f,
		outerMargin: Float = min(2.75f, max(0.8f, spacing * 0.10f)),
		edgeMode: MeshEdgeMode = MeshEdgeMode.SINGLE,
		edgeWidth: Float = 10f,
		fillAlgorithm: MeshFillAlgorithm = MeshFillAlgorithm.GRADED_POISSON,
		suppressBoundaryDiagonals: Boolean = false,
		fillParameters: MeshFillParameters = MeshFillParameters(),
		unitScale: Float = 1f,
		detail: Float = 1f,
		wrap: Float = 0f,
		coverAllAlpha: Boolean = false,
	): Result? {
		if (width <= 0 || height <= 0 || width.toLong() * height * 4 > rgba.size ||
			!spacing.isFinite() || !interiorSpacing.isFinite() ||
			!outerMargin.isFinite() || !edgeWidth.isFinite() || edgeWidth < 0f) return null
		// Mesh near the scale the lengths are measured in: every pixel tolerance below is a multiple of the
		// working pixels per mesh unit, so it holds at any resolution. At a [detail] above one the structure is
		// traced finer than a mesh unit while vertex spacing, margins and tolerances stay in mesh units.
		val traceDetail = if (detail.isFinite() && detail > 1f) detail else 1f
		MeshResolution.reduce(width, height, rgba, if (traceDetail > 1f) unitScale / traceDetail else unitScale)?.let { reduced ->
			val unit = unitScale.toDouble() / reduced.scale
			return working(reduced.width, reduced.height, reduced.rgba, alphaThreshold, coverAllAlpha, spacing * unit, interiorSpacing * unit,
				outerMargin * unit, edgeMode, edgeWidth * unit, fillAlgorithm, suppressBoundaryDiagonals, fillParameters, unit,
				MeshWrap.radius(wrap, unit))
				?.scaledBy(reduced.scale)
		}
		val unit = if (traceDetail > 1f) max(1.0, unitScale.toDouble()) else 1.0
		return working(width, height, rgba, alphaThreshold, coverAllAlpha, spacing * unit, interiorSpacing * unit, outerMargin * unit,
			edgeMode, edgeWidth * unit, fillAlgorithm, suppressBoundaryDiagonals, fillParameters, unit, MeshWrap.radius(wrap, unit))
	}

	/**
	 * The mesh of [rgba] at its own pixels, the working pixels: [unit] of them make one mesh unit, and every
	 * length - the settings' and the generator's own tolerances - is in working pixels. A [wrapRadius] above zero
	 * closes the mask at that radius before tracing ([MeshWrap]).
	 */
	private fun working(
		width: Int,
		height: Int,
		rgba: ByteArray,
		alphaThreshold: Int,
		coverAllAlpha: Boolean,
		spacing: Double,
		interiorSpacing: Double,
		outerMargin: Double,
		edgeMode: MeshEdgeMode,
		edgeWidth: Double,
		fillAlgorithm: MeshFillAlgorithm,
		suppressBoundaryDiagonals: Boolean,
		fillParameters: MeshFillParameters,
		unit: Double,
		wrapRadius: Double = 0.0,
	): Result? = StreamlineMesher.mesh(width, height, rgba, alphaThreshold, coverAllAlpha, spacing, interiorSpacing, outerMargin,
		edgeMode, edgeWidth, fillAlgorithm, suppressBoundaryDiagonals, fillParameters, unit, wrapRadius)

	/** The same mesh in a raster [scale] times larger; topology and loops are unchanged. */
	private fun Result.scaledBy(scale: Double): Result {
		val factor = scale.toFloat()
		return copy(positions = FloatArray(positions.size) { positions[it] * factor })
	}
}
