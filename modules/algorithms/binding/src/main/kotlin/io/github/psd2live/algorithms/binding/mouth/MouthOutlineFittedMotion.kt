/** Evaluates fitted-mouth centerline poses into outline ribbon offset grids and blend shapes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierSourceBounds
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Rgb

/** A fitted-mouth provider samples this ribbon's centerline in aligned canvas pixels. */
class MouthOutlineFittedMotion(
    columns: List<MouthColumn>,
    side: Int,
    thickness: Float,
    private val frame: ModifierSourceBounds,
) {
    private val stroke = MouthOutlineStroke(columns, side, thickness)
    val sourcePath = MouthContour.crossedPath(columns, side)
    private val rest = stroke.parentPositions(frame)

    /** Absolute XY at each centerline sample in [sourcePath], in the same order and coordinate space. */
    data class PathPose(val points: List<Pair<Float, Float>>)

    /** Null opacity inherits rest opacity. A supplied value is a share of the ribbon's source opacity. */
    data class ShapePose(val pose: PathPose, val openingOpacity: Float? = null)

    data class Input(
        val geometry: KeyGrid<PathPose>,
        val shapes: List<BlendBinding<ShapePose>> = emptyList(),
    )

    data class RestChannels(
        val sourceOpacity: Float,
        val opacity: Float,
        val drawOrder: Float,
        val multiplyColor: Rgb,
        val screenColor: Rgb,
    )

    data class Result(
        val geometry: KeyGrid<MeshOffsets>,
        val shapes: List<BlendBinding<MeshShape>>,
    )

    fun geometry(input: KeyGrid<PathPose>, checkpoint: () -> Unit = {}): KeyGrid<MeshOffsets> {
        val axes = input.axes
        require(axes.map { it.parameter }.distinct().size == axes.size)
        require(axes.all { axis -> !axis.keys.isEmpty() && ordered(axis.keys.shared()) })
        val expected = axes.fold(1L) { count, axis ->
            (count * axis.keys.size).also { require(it <= 262144) }
        }
        require(input.cells.size.toLong() == expected)
        val seen = HashSet<List<Int>>()
        val cells = input.cells.map { cell ->
            checkpoint()
            val key = cell.coordinate.shared()
            require(key.size == axes.size && key.indices.all { key[it] in 0 until axes[it].keys.size } && seen.add(key.toList()))
            KeyCell(Ints.of(key), meshOffsets(delta(cell.form)))
        }
        return KeyGrid(axes.map { KeyAxis(it.parameter, Floats.of(it.keys.shared())) }, cells)
    }

    fun evaluate(input: Input, channels: RestChannels, checkpoint: () -> Unit = {}): Result {
        val geometry = geometry(input.geometry, checkpoint)
        val shapes = input.shapes.map { binding ->
            checkpoint()
            require(ordered(binding.keys.shared()) && binding.shapes.size == binding.keys.size && binding.neutralIndex in 0 until binding.keys.size)
            BlendBinding(binding.parameter, Floats.of(binding.keys.shared()), binding.neutralIndex,
                binding.shapes.map { sample ->
                    sample?.let {
                        checkpoint()
                        val opening = it.openingOpacity
                        require(opening == null || opening in 0f..1f)
                        meshShape(delta(it.pose), channels.drawOrder,
                            opening?.times(channels.sourceOpacity) ?: channels.opacity,
                            channels.multiplyColor, channels.screenColor)
                    }
                }, binding.limits.toList())
        }
        return Result(geometry, shapes)
    }

    private fun delta(pose: PathPose): FloatArray {
        require(pose.points.size == sourcePath.size && pose.points.all { (x, y) -> x.isFinite() && y.isFinite() }) {
            "Expected a finite fitted pose for every ribbon centerline sample"
        }
        val points = pose.points.iterator()
        return stroke.delta(frame, rest) { _, _ -> points.next() }
    }

    private fun ordered(keys: FloatArray) =
        keys.indices.all { keys[it].isFinite() && (it == 0 || keys[it] > keys[it - 1]) }
}
