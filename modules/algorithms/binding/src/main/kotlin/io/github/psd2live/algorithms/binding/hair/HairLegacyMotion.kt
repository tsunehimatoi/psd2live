/** Generates follow and sway lattice key grids for legacy front and back hair planes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.LatticePointsInterpolator
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints

/** Source measurements are in aligned canvas pixels, except for the roll pivot in canvas pixels. */
object HairLegacyMotion {
    enum class Plane(val token: String, val rows: Int) {
        FRONT("Front", 4), BACK("Back", 6);

        val follow = "DeformHair${token}Follow"
        val sway = "DeformHair${token}Physics"
        val parameter = "ParamHair$token"
    }

    data class Tuning(val turn: Float, val tilt: Float, val perspective: Float, val sway: Float, val curl: Float, val roll: Float)
    data class Frame(val hair: Bounds, val head: Bounds, val pivot: ScaffoldHead.Point, val chinY: Float)

    val turnAxes = setOf("ParamAngleX", "ParamAngleY", "ParamAngleZ")
    private val headAxes = turnAxes.mapIndexed { index, id ->
        val limit = when (index) { 0 -> 30f; 1 -> 20f; else -> 30f }
        KeyAxis(id, Floats.values(-limit, 0f, limit))
    }

    fun follow(frame: Frame, tuning: Tuning, activeAxes: Set<String>, holdTurn: Boolean,
               checkpoint: () -> Unit = {}): KeyGrid<LatticePoints> {
        val (hair, head, pivot, chin) = frame
        fun x(value: Float) = (value - head.left) / head.width.coerceAtLeast(1e-4f)
        fun y(value: Float) = (value - head.top) / head.height.coerceAtLeast(1e-4f)
        val inHead = Bounds(x(hair.left), y(hair.top), x(hair.right), y(hair.bottom))
        val hold = tuning.roll / 100f
        val bends = hold > 0f && hair.bottom > chin + hair.height * 0.1f
        val axes = if (bends) headAxes else headAxes.take(2)
        val roll = HairFollowMotion.Roll(pivot.x, pivot.y, chin, hold)
        val grid = lattice(4, axes, checkpoint) { u, v, values ->
            val (px, py) = HairFollowMotion.point(inHead, u, v, if (holdTurn) 0f else values[0],
                if (holdTurn) 0f else values[1], -tuning.turn / 100f, -tuning.tilt / 100f, tuning.perspective / 100f)
            if (!bends) px to py else {
                val (dx, dy) = roll.turnBack(hair.left + u * hair.width, hair.top + v * hair.height, hair.bottom, values[2])
                px + dx / head.width to py + dy / head.height
            }
        }
        return requireNotNull(BindingProjection.restrict(grid, activeAxes, emptyMap(), LatticePointsInterpolator, checkpoint))
    }

    fun sway(plane: Plane, frame: Bounds, tuning: Tuning, active: Boolean,
             checkpoint: () -> Unit = {}): KeyGrid<LatticePoints> {
        val scale = minOf(frame.width, frame.height).coerceAtLeast(1f)
        val sway = scale / frame.width.coerceAtLeast(1f) * (tuning.sway / 100f)
        val curl = scale / frame.height.coerceAtLeast(1f) * (tuning.curl / 100f)
        val axis = KeyAxis(plane.parameter, Floats.values(-1f, 0f, 1f))
        val grid = lattice(plane.rows, listOf(axis), checkpoint) { u, v, values ->
            val swing = values[0]
            val weight = v * v * v
            (u + swing * sway * weight) to (v - swing * swing * curl * weight)
        }
        return if (active) grid else requireNotNull(BindingProjection.restrict(grid, emptySet(), emptyMap(), LatticePointsInterpolator, checkpoint))
    }

    private fun lattice(rows: Int, axes: List<KeyAxis>, checkpoint: () -> Unit,
                        point: (Float, Float, FloatArray) -> Pair<Float, Float>): KeyGrid<LatticePoints> =
        KeyGrid(axes, BindingAxes.coordinates(axes.asReversed()).map { reversed ->
            checkpoint()
            val coordinate = IntArray(reversed.size) { reversed[reversed.size - 1 - it] }
            val values = FloatArray(axes.size) { axes[it].keys[coordinate[it]] }
            val points = FloatArray((rows + 1) * 4 * 2)
            var index = 0
            for (row in 0..rows) for (column in 0..3) {
                val (x, y) = point(column.toFloat() / 3, row.toFloat() / rows, values)
                points[index++] = x
                points[index++] = y
            }
            KeyCell(Ints.wrap(coordinate), latticePoints(points))
        })
}
