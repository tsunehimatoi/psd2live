/** Legacy eye blink, iris form, gaze lattice, and closed-drawing keygrid generators. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.MeshOffsets

/** Legacy eye motion in head-aligned source pixels, with offsets expressed in the scaffold parent. */
object EyeLegacyMotion {
    const val leftOpen = "ParamEyeLOpen"
    const val rightOpen = "ParamEyeROpen"
    const val gazeX = "ParamEyeBallX"
    const val gazeY = "ParamEyeBallY"
    const val irisForm = "ParamEyeBallForm"

    data class Tuning(
        val blinkCorner: Float,
        val blinkDepth: Float,
        val lashSquash: Float,
        val irisSquash: Float,
        val irisStretch: Float,
        val gazeX: Float,
        val gazeY: Float,
    ) {
        init {
            require(listOf(blinkCorner, blinkDepth, lashSquash, irisSquash, irisStretch, gazeX, gazeY).all(Float::isFinite))
        }
    }

    fun blink(
        positions: FloatArray,
        frame: Bounds,
        eye: ScaffoldMesh.Geometry.Eye,
        side: Side,
        faceCenterX: Float,
        checkpoint: () -> Unit = {},
    ): KeyGrid<MeshOffsets> {
        val parameters = if (side == Side.NONE) listOf(leftOpen, rightOpen) else listOf(open(side))
        val axes = parameters.map { KeyAxis(it, Floats.values(0f, 1f)) }
        val width = frame.width.coerceAtLeast(1e-4f)
        val height = frame.height.coerceAtLeast(1e-4f)
        val closed = FloatArray(positions.size)
        for (i in positions.indices step 2) {
            if (i % 1024 == 0) checkpoint()
            val (x, y) = ScaffoldMesh.eyePoint(positions[i], positions[i + 1], eye)
            closed[i] = (x - positions[i]) / width
            closed[i + 1] = (y - positions[i + 1]) / height
        }
        // Native grids enumerate the last axis first. Open keys preserve the sign of zero.
        val coordinates = if (side == Side.NONE) listOf(Ints.values(0, 0), Ints.values(0, 1), Ints.values(1, 0), Ints.values(1, 1))
            else listOf(Ints.values(0), Ints.values(1))
        return KeyGrid(axes, coordinates.map { coordinate ->
            val deltas = FloatArray(positions.size) { i ->
                val axis = if (side == Side.NONE && positions[i - i % 2] < faceCenterX) 1 else 0
                closed[i] * (1f - coordinate[axis])
            }
            KeyCell(coordinate, meshOffsets(deltas))
        })
    }

    fun iris(
        positions: FloatArray,
        frame: Bounds,
        iris: ScaffoldMesh.Geometry.Iris,
        checkpoint: () -> Unit = {},
    ): KeyGrid<MeshOffsets> {
        val keys = Floats.values(-1f, 0f, 1f)
        val width = frame.width.coerceAtLeast(1e-4f)
        val height = frame.height.coerceAtLeast(1e-4f)
        return KeyGrid(listOf(KeyAxis(irisForm, keys)), (0 until keys.size).map { index ->
            val key = keys[index]
            val deltas = FloatArray(positions.size)
            for (i in positions.indices step 2) {
                if (i % 1024 == 0) checkpoint()
                val (x, y) = ScaffoldMesh.irisPoint(positions[i], positions[i + 1], iris, key)
                deltas[i] = (x - positions[i]) / width
                deltas[i + 1] = (y - positions[i + 1]) / height
            }
            KeyCell(Ints.values(index), meshOffsets(deltas))
        })
    }

    fun gaze(tuning: Tuning): KeyGrid<LatticePoints> {
        val keys = Floats.values(-1f, 0f, 1f)
        return KeyGrid(listOf(KeyAxis(gazeX, keys), KeyAxis(gazeY, keys)), buildList {
            for (xIndex in 0 until keys.size) for (yIndex in 0 until keys.size) {
                val x = keys[xIndex]
                val y = keys[yIndex]
                val points = FloatArray(18)
                for (row in 0..2) for (column in 0..2) {
                    val i = (row * 3 + column) * 2
                    points[i] = column / 2f + x * tuning.gazeX / 100f
                    points[i + 1] = row / 2f - y * tuning.gazeY / 100f
                }
                add(KeyCell(Ints.values(xIndex, yIndex), latticePoints(points)))
            }
        })
    }

    fun closedDrawing(side: Side): KeyGrid<ChannelValue> {
        val keys = Floats.values(0f, 1f)
        return KeyGrid(listOf(KeyAxis(open(side), keys)), (0 until keys.size).map { index ->
            KeyCell(Ints.values(index), ChannelValue.Scalar(1f - keys[index]))
        })
    }

    private fun open(side: Side) = if (side == Side.LEFT) leftOpen else rightOpen
}
