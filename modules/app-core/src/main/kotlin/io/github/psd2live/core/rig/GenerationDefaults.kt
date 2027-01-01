/** Provides default mesh generation settings and minimum atlas size calculation helpers. */
package io.github.psd2live.core

import io.github.psd2live.document.*
/** Defaults used by both generation editors and neutral document commands. */
fun PipelineConfig.defaultMeshSettings(tag: SemanticTag?): MeshSettings = MeshSettings(
    outerMargin = meshOuterMargin,
    edgeMode = if (tag == SemanticTag.FACE) MeshEdgeMode.DOUBLE else meshEdgeMode,
    edgeWidth = meshEdgeWidth,
    maxEdgeDistance = meshMaxEdgeDistance,
    interiorDensity = meshInteriorDensity,
    fillAlgorithm = meshFillAlgorithm,
    suppressBoundaryDiagonals = meshSuppressBoundaryDiagonals,
    fillParameters = meshFillParameters,
    wrap = meshWrap,
)

fun minimumAtlasSize(analysis: PipelineAnalysis?, padding: Int): Int {
    val valid = analysis?.layers?.filter { it.source.raster.width > 0 && it.source.raster.height > 0 && it.opaquePixels > 0 }
        ?.takeIf { it.isNotEmpty() } ?: return 1024
    val largest = valid.maxOf { maxOf(it.source.raster.width, it.source.raster.height) + padding * 2 }
    var size = 256
    while (size < largest && size < 16384) size = size shl 1
    return size.coerceIn(256, 16384)
}
