/** Builds source-space mouth owner fill geometry and contour-bound upper/lower deform paths. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierSourceBounds
import io.github.psd2live.format.model.DeformPath
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.MeshGeometry
import java.util.UUID

/** Source-space fill geometry and the two paths attached to its shared contour columns. */
object MouthOutlineOwner {
    private const val DEFAULT_WIDTH = 50f
    private const val DEFAULT_HARDNESS = 50f

    /** This is a source parent ID, before scaffold aliases are applied. */
    fun headOnMesh(canonicalParent: String?, fittedFaceCarries: Boolean = false): Boolean =
        !BindingWrap.hasAncestorWithPrefix(emptyMap<String, String?>(), canonicalParent, "DeformMouthShape") &&
            !fittedFaceCarries

    /** Ancestor-aware check for rigs where an intermediate wrapper sits under `DeformMouthShape*`. */
    fun headOnMesh(parents: Map<String, String?>, parentId: String?, fittedFaceCarries: Boolean = false): Boolean =
        !BindingWrap.hasAncestorWithPrefix(parents, parentId, "DeformMouthShape") && !fittedFaceCarries

    fun mesh(
        contour: MouthContour.Contour,
        frame: ModifierSourceBounds,
        sourceLeft: Float,
        sourceTop: Float,
        width: Float,
        height: Float,
        toCanvas: (Float, Float) -> Pair<Float, Float>,
    ): MeshGeometry {
        val points = contour.positions
        val positions = FloatArray(points.size)
        val uvs = FloatArray(points.size)
        for (i in points.indices step 2) {
            val x = points[i]
            val y = points[i + 1]
            positions[i] = (x - frame.left) / (frame.right - frame.left).coerceAtLeast(1e-4f)
            positions[i + 1] = (y - frame.top) / (frame.bottom - frame.top).coerceAtLeast(1e-4f)
            val (canvasX, canvasY) = toCanvas(x, y)
            uvs[i] = (canvasX - sourceLeft).coerceIn(0f, width)
            uvs[i + 1] = (canvasY - sourceTop).coerceIn(0f, height)
        }
        return MeshGeometry(Floats.wrap(positions), Floats.wrap(uvs), Ints.wrap(contour.triangles))
    }

    fun paths(owner: String, mesh: MeshGeometry): List<DeformPath> {
        val lastColumn = MouthContour.DEFAULT_SEGMENTS
        val positions = mesh.positions.shared()
        val indices = mesh.indices.shared()
        if (positions.size / 2 < (lastColumn + 1) * 3) return emptyList()
        val columns = (0..8).map { (it * lastColumn + 4) / 8 }
        val paths = listOf("upper" to 0, "lower" to 2).map { (role, row) ->
            val points = columns.mapNotNull { column ->
                val i = (column * 3 + row) * 2
                try {
                    BindingPaths.bind(positions, indices, positions[i], positions[i + 1],
                        corner = column == 0 || column == lastColumn)
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            if (points.size < 2) return emptyList()
            DeformPath(pathId(owner, role), owner, points, DEFAULT_WIDTH, DEFAULT_HARDNESS,
                closed = false, editLevel = 2)
        }
        return paths
    }

    fun pathId(owner: String, role: String): String =
        UUID.nameUUIDFromBytes("psd2live:generated-path:$owner:$role".encodeToByteArray()).toString()
}
