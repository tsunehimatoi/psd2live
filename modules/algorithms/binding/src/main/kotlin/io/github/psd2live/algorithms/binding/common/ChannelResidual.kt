/** Composes generated mesh channel changes with authored channel residuals. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.EPS_KEY
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.flagAt
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.*
import kotlin.math.abs

/** Composes generated channel changes with authored channel residuals. */
object ChannelResidual {
    fun channels(current: RigIR, actual: Mesh, previous: Mesh, desired: Mesh,
                 checkpoint: () -> Unit): Channels {
        val live = current.parameters.associateBy { it.id }
        val channelIds = actual.channels.keys + previous.channels.keys + desired.channels.keys
        return channelIds.associateWith { channel ->
            val axes = unionAxes((actual.channels[channel]?.axes.orEmpty() + previous.channels[channel]?.axes.orEmpty() +
                desired.channels[channel]?.axes.orEmpty()).filter { it.parameter in live })
            val cells = coordinates(axes, 4).map { coordinate ->
                checkpoint()
                val pose = axes.indices.associate { axes[it].parameter to axes[it].keys[coordinate[it]] }
                fun parameter(d: Mesh, id: String): Float {
                    val value = pose[id] ?: live[id]?.default ?: 0f
                    // A generated switch may acquire a larger range. Project its old automatic
                    // contribution to the nearest old knot, including the authored residual on
                    // that contribution; falling back to static channels would discard that residual.
                    if (previous.channels[channel]?.axes.orEmpty().any { it.parameter == id }) {
                        val axis = d.channels[channel]?.axes?.singleOrNull { it.parameter == id }
                        if (axis != null) return value.coerceIn(axis.keys[0], axis.keys[axis.keys.size - 1])
                    }
                    return value
                }
                fun scalar(d: Mesh) = d.channels.scalarAt(channel,
                    if (channel == Channel.DRAW_ORDER) d.drawOrder else d.opacity, paramValue = { parameter(d, it) })
                fun color(d: Mesh) = d.channels.colorAt(channel,
                    if (channel == Channel.MULTIPLY_COLOR) d.multiply else d.screen, paramValue = { parameter(d, it) })
                val value = when (channel) {
                    Channel.DRAW_ORDER, Channel.OPACITY, Channel.GLUE_INTENSITY ->
                        ChannelValue.Scalar(scalar(actual) - scalar(previous) + scalar(desired))
                    Channel.MULTIPLY_COLOR, Channel.SCREEN_COLOR -> {
                        val a = color(actual); val b = color(previous); val c = color(desired)
                        ChannelValue.Color(Rgb(a.red - b.red + c.red, a.green - b.green + c.green, a.blue - b.blue + c.blue))
                    }
                    Channel.FLIP_X, Channel.FLIP_Y -> {
                        val a = actual.channels.flagAt(channel, false, paramValue = { parameter(actual, it) })
                        val b = previous.channels.flagAt(channel, false, paramValue = { parameter(previous, it) })
                        ChannelValue.Flag(if (a != b) a else desired.channels.flagAt(channel, false, paramValue = { parameter(desired, it) }))
                    }
                }
                KeyCell(coordinate, value)
            }
            KeyGrid(axes, cells)
        }
    }

    /** All current knot values survive; generated near-duplicates use the existing knot. */
    internal fun unionAxes(input: List<KeyAxis>): List<KeyAxis> = input.groupBy { it.parameter }.map { (id, axes) ->
        val values = mutableListOf<Float>()
        axes.forEach { axis -> axis.keys.shared().forEach { value -> if (values.none { abs(it - value) < EPS_KEY }) values += value } }
        KeyAxis(id, Floats.wrap(values.sorted().toFloatArray()))
    }

    internal fun coordinates(axes: List<KeyAxis>, components: Int): List<Ints> {
        var count = 1L
        for (axis in axes) {
            require(!axis.keys.isEmpty()) { "Generation migration has an empty axis" }
            count = Math.multiplyExact(count, axis.keys.size.toLong())
            require(count <= 262144 && count * components <= 16777216) { "Generation migration exceeds the keyform allocation limit" }
        }
        return (0 until count.toInt()).map { index ->
            var value = index
            Ints.wrap(IntArray(axes.size) { axis -> (value % axes[axis].keys.size).also { value /= axes[axis].keys.size } })
        }
    }
}
