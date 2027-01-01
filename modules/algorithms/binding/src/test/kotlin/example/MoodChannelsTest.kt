/** Verifies [MoodChannels] combines cheek warmth and gloom in canonical axis order while preserving tracks. */
package example

import io.github.psd2live.algorithms.binding.MoodChannels
import io.github.psd2live.format.model.*
import kotlin.test.*

class MoodChannelsTest {
    @Test fun combinesWarmthAndDarknessInCanonicalAxisOrderAndPreservesExistingTracks() {
        val result = MoodChannels.apply(emptyMap(), .3f, 1f, true, true, true, restOpacity = 1f)
        val color = result[Channel.MULTIPLY_COLOR]!!
        assertEquals(listOf("ParamCheek", "ParamGloom"), color.axes.map { it.parameter })
        assertEquals(listOf(listOf(0, 0), listOf(0, 1), listOf(1, 0), listOf(1, 1)), color.cells.map { it.coordinate.shared().toList() })
        val last = (color.cells.last().form as ChannelValue.Color).color
        assertEquals(.87f, last.red, .00001f)
        assertEquals(.57f, last.green, .00001f)
        assertEquals(.622f, last.blue, .00001f)
        assertEquals(.15f, (result[Channel.OPACITY]!!.cells.last().form as ChannelValue.Scalar).value, .00001f)
        assertSame(result, MoodChannels.apply(result, .6f, 2f, true, true, true, restOpacity = 1f))
        val empty = emptyMap<Channel, KeyGrid<ChannelValue>>()
        assertSame(empty, MoodChannels.apply(empty, 0f, 0f, false, true, true, restOpacity = 1f))
    }
}
