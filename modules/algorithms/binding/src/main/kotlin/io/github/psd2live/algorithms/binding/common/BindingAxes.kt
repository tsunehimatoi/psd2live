/** Provides keyform axis union and bounded grid coordinate enumeration for binding algorithms. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.EPS_KEY
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import kotlin.math.abs

/** Shared keyform axis union and bounded coordinate enumeration. */
object BindingAxes {
	/** Axes with every knot of [input] per parameter, in first-seen order; near-duplicate knots merge. */
	fun unionAxes(input: List<KeyAxis>): List<KeyAxis> = input.groupBy { it.parameter }.map { (id, axes) ->
		val values = ArrayList<Float>()
		axes.forEach { axis -> axis.keys.shared().forEach { value -> if (values.none { abs(it - value) < EPS_KEY }) values += value } }
		KeyAxis(id, Floats.wrap(values.sorted().toFloatArray()))
	}

	/** Every coordinate of a grid over [axes], first axis fastest. */
	fun coordinates(axes: List<KeyAxis>): List<Ints> {
		var count = 1L
		for (axis in axes) {
			require(!axis.keys.isEmpty()) { "Art primitive keyform axis is empty" }
			count = Math.multiplyExact(count, axis.keys.size.toLong())
			require(count <= 262144) { "Art primitive keyforms exceed the allocation limit" }
		}
		return (0 until count.toInt()).map { index ->
			var value = index
			Ints.wrap(IntArray(axes.size) { axis -> (value % axes[axis].keys.size).also { value /= axes[axis].keys.size } })
		}
	}

	fun key(axes: List<KeyAxis>, coordinate: Ints): Map<String, Float> =
		axes.indices.associate { axes[it].parameter to axes[it].keys[coordinate[it]] }
}
