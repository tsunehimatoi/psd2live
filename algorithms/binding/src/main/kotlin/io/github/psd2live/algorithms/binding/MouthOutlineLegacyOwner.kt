package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierSourceBounds
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.RigIR
import kotlin.math.abs

/** Legacy opening motion and the geometry correction on an authored tessellation. */
object MouthOutlineLegacyOwner {
    private const val form = "ParamMouthForm"
    private const val open = "ParamMouthOpenY"

    fun grid(
        points: FloatArray,
        frame: ModifierSourceBounds,
        motion: MouthOutlineMotion,
        exactClose: Boolean,
        checkpoint: () -> Unit = {},
    ): KeyGrid<MeshOffsets> {
        val forms = floatArrayOf(-1f, 0f, 1f)
        val openings = floatArrayOf(0f, 0.5f, 1f)
        val width = (frame.right - frame.left).coerceAtLeast(1e-4f)
        val height = (frame.bottom - frame.top).coerceAtLeast(1e-4f)
        val cells = buildList {
            for ((f, formValue) in forms.withIndex()) for ((o, opening) in openings.withIndex()) {
                checkpoint()
                val offsets = FloatArray(points.size)
                for (i in points.indices step 2) {
                    if (i % 1024 == 0) checkpoint()
                    val (x, y) = motion.point(points[i], points[i + 1], formValue, opening, exactClose)
                    offsets[i] = (x - points[i]) / width
                    offsets[i + 1] = (y - points[i + 1]) / height
                }
                add(KeyCell(Ints.values(f, o), meshOffsets(offsets)))
            }
        }
        return KeyGrid(listOf(KeyAxis(form, Floats.wrap(forms)), KeyAxis(open, Floats.wrap(openings))), cells)
    }

    /**
     * Computes the correction in normalized owner coordinates with a shared atlas placement.
     * The caller is responsible for any corresponding parent frame changes.
     * Untouched source geometry adopts the native contour. On an authored tessellation only the
     * automatic motion changes, with both native surfaces sampled at the authored UVs.
     */
    fun merge(
        model: RigIR,
        actual: Mesh,
        previous: Mesh,
        desired: Mesh,
        preserveTopology: Boolean,
        checkpoint: () -> Unit = {},
    ): Mesh {
        require(actual.id == previous.id && actual.id == desired.id)
        require(actual.parent == previous.parent && actual.parent == desired.parent)
        require(previous.shapes.isEmpty() && desired.shapes.isEmpty()) {
            "Legacy outline owner does not generate blend shapes"
        }
        val mesh = requireNotNull(actual.geometry)
        val old = requireNotNull(previous.geometry)
        val next = requireNotNull(desired.geometry)
        if (!preserveTopology && actual.shapes.isEmpty() &&
            mesh.positions == old.positions && mesh.uvs == old.uvs &&
            mesh.indices == old.indices && actual.offsets == previous.offsets
        ) return actual.copy(geometry = next, offsets = desired.offsets)

        val local = model.copy(meshes = listOf(actual.copy(parent = null)), deformers = emptyList(), glues = emptyList())
        val oldProjection = local.copy(meshes = listOf(previous.copy(parent = null)))
        val newProjection = local.copy(meshes = listOf(desired.copy(parent = null)))
        val geometry = GeometryResidual.geometry(local, oldProjection, newProjection, actual.id,
            sources(old, mesh, checkpoint), sources(next, mesh, checkpoint), checkpoint)
        return actual.copy(offsets = geometry)
    }

    private fun sources(from: MeshGeometry, to: MeshGeometry, checkpoint: () -> Unit): List<VertexSource> {
        val fromUvs = from.uvs.shared()
        val fromIndices = from.indices.shared()
        val fromCount = fromUvs.size / 2
        val toUvs = to.uvs.shared()
        val toCount = toUvs.size / 2
        if (fromUvs.contentEquals(toUvs)) return List(toCount) { VertexSource.FromOld(it) }
        return List(toCount) { vertex ->
            checkpoint()
            val x = toUvs[vertex * 2]
            val y = toUvs[vertex * 2 + 1]
            val nearest = (0 until fromCount).minBy { index ->
                val dx = fromUvs[index * 2] - x
                val dy = fromUvs[index * 2 + 1] - y
                dx * dx + dy * dy
            }
            if (abs(fromUvs[nearest * 2] - x) <= 1e-7f && abs(fromUvs[nearest * 2 + 1] - y) <= 1e-7f) {
                VertexSource.FromOld(nearest)
            } else {
                val point = BindingPaths.bind(fromUvs, fromIndices, x, y)
                if (minOf(point.wa, point.wb, point.wc) < -1e-4f) VertexSource.FromOld(nearest)
                else {
                    val a = point.wa.coerceAtLeast(0f)
                    val b = point.wb.coerceAtLeast(0f)
                    val c = point.wc.coerceAtLeast(0f)
                    val sum = a + b + c
                    VertexSource.BarycentricOf(point.a, point.b, point.c, a / sum, b / sum, c / sum)
                }
            }
        }
    }
}
