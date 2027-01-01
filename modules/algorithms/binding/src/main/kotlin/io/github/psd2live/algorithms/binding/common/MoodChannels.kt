/** Builds ParamCheek and ParamGloom multiply-color and opacity keyform grids. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Rgb

/** Local color/opacity algorithm shared by complete generation and incremental source templates. */
object MoodChannels {
    val parameters = setOf("ParamCheek", "ParamGloom")

    fun apply(grids: Channels, warmth: Float, darkness: Float, highlight: Boolean, cheek: Boolean,
              gloom: Boolean, restOpacity: Float): Channels {
        if (!cheek && !gloom) return grids
        var out = grids
        val unitKeys = Floats.values(0f, 1f)
        val axes = listOfNotNull(
            KeyAxis("ParamCheek", unitKeys).takeIf { cheek && warmth > 0f },
            KeyAxis("ParamGloom", unitKeys).takeIf { gloom && darkness > 0f })
        if (axes.isNotEmpty() && Channel.MULTIPLY_COLOR !in out) {
            val cells = mutableListOf<KeyCell<ChannelValue>>()
            fun visit(index: Int, coordinate: IntArray) {
                if (index < axes.size) {
                    for (key in 0..1) { coordinate[index] = key; visit(index + 1, coordinate) }
                } else {
                    val c = if (axes.first().parameter == "ParamCheek") coordinate.first() * warmth else 0f
                    val g = (if (axes.last().parameter == "ParamGloom") coordinate.last().toFloat() else 0f) * darkness * .13f
                    cells += KeyCell(Ints.of(coordinate), ChannelValue.Color(Rgb(
                        (1f - g).coerceIn(0f, 1f), (1f - c - g).coerceIn(0f, 1f), (1f - c - .6f * g).coerceIn(0f, 1f))))
                }
            }
            visit(0, IntArray(axes.size))
            out = out + (Channel.MULTIPLY_COLOR to KeyGrid(axes, cells))
        }
        if (gloom && highlight && restOpacity > 0f && Channel.OPACITY !in out) {
            out = out + (Channel.OPACITY to KeyGrid(listOf(KeyAxis("ParamGloom", unitKeys)),
                (0..1).map { KeyCell(Ints.values(it), ChannelValue.Scalar(restOpacity * (1f - .85f * it))) }))
        }
        return out
    }
}
