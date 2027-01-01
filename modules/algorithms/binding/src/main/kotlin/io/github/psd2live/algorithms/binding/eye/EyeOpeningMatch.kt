/** Observation-based matcher linking eye layers to compatible eye openings. */
package io.github.psd2live.algorithms.binding

/** Source observations needed to find the matching opening without using generated masks. */
data class EyeOpeningObservation(
    val id: String,
    val sourceId: String,
    val side: Side,
    val bounds: Bounds,
    val centroidX: Float,
    val centroidY: Float,
    val groupPath: String,
    val switchParameter: String?,
    val switchId: Int?,
)

/** Numeric name suffixes do not declare alternative drawings. */
object EyeOpeningMatch {
    fun select(layer: EyeOpeningObservation, openings: List<EyeOpeningObservation>): List<EyeOpeningObservation> {
        val sides = if (layer.side == Side.NONE) listOf(Side.LEFT, Side.RIGHT) else listOf(layer.side)
        return sides.mapNotNull { side ->
            val compatible = openings.filter { it.side == side || it.side == Side.NONE }
            val state = compatible.filter {
                it.switchParameter != null && it.switchParameter == layer.switchParameter && it.switchId == layer.switchId
            }.ifEmpty { compatible.filter { it.switchParameter == null } }
            val candidates = state.ifEmpty { compatible }
            selectNearestOpening(
                candidates = candidates,
                targetGroupPath = layer.groupPath,
                targetCentroidX = layer.centroidX,
                targetCentroidY = layer.centroidY,
                groupPath = { it.groupPath },
                boundsLeft = { it.bounds.left },
                boundsTop = { it.bounds.top },
                boundsRight = { it.bounds.right },
                boundsBottom = { it.bounds.bottom },
                centroidX = { it.centroidX },
                centroidY = { it.centroidY },
                tieBreaker = { it.sourceId },
            )
        }.distinctBy { it.sourceId }
    }
}

internal fun <T> selectNearestOpening(
    candidates: List<T>,
    targetGroupPath: String,
    targetCentroidX: Float,
    targetCentroidY: Float,
    groupPath: (T) -> String,
    boundsLeft: (T) -> Float,
    boundsTop: (T) -> Float,
    boundsRight: (T) -> Float,
    boundsBottom: (T) -> Float,
    centroidX: (T) -> Float,
    centroidY: (T) -> Float,
    tieBreaker: (T) -> String,
): T? {
    val targetPath = targetGroupPath.split('/')
    return candidates.minWithOrNull(compareByDescending<T> { candidate ->
        targetPath.zip(groupPath(candidate).split('/')).takeWhile { it.first == it.second }.size
    }.thenBy { candidate ->
        val dx = targetCentroidX - targetCentroidX.coerceIn(boundsLeft(candidate), boundsRight(candidate))
        val dy = targetCentroidY - targetCentroidY.coerceIn(boundsTop(candidate), boundsBottom(candidate))
        dx * dx + dy * dy
    }.thenBy { candidate ->
        val dx = targetCentroidX - centroidX(candidate)
        val dy = targetCentroidY - centroidY(candidate)
        dx * dx + dy * dy
    }.thenBy(tieBreaker))
}
