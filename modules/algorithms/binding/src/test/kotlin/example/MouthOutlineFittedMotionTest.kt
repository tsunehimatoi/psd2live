/** Verifies [MouthOutlineFittedMotion] converts fitted samples into ribbon keyforms with limits and opacity. */
package example

import io.github.psd2live.algorithms.binding.MouthColumn
import io.github.psd2live.algorithms.binding.MouthOutlineFittedMotion
import io.github.psd2live.algorithms.binding.MouthOutlineFittedMotion.Input
import io.github.psd2live.algorithms.binding.MouthOutlineFittedMotion.PathPose
import io.github.psd2live.algorithms.binding.MouthOutlineFittedMotion.RestChannels
import io.github.psd2live.algorithms.binding.MouthOutlineFittedMotion.ShapePose
import io.github.psd2live.algorithms.binding.MouthOutlineStroke
import io.github.psd2live.core.modifier.ModifierSourceBounds
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Rgb
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MouthOutlineFittedMotionTest {
    private val columns = List(25) { i -> (i + 3f).let { x -> MouthColumn(x to 2f, x to 6f) } }
    private val frame = ModifierSourceBounds(0f, 0f, 32f, 16f)
    private val motion = MouthOutlineFittedMotion(columns, 0, 1.5f, frame)
    private val channels = RestChannels(.8f, .2f, 300f, Rgb.White, Rgb.Black)

    @Test
    fun `fitted samples produce ribbon keyforms with capture limits and opacity`() {
        val open = "ParamMouthOpenY"
        val vowel = "ParamMouthA"
        val rest = PathPose(motion.sourcePath)
        val posed = PathPose(motion.sourcePath.map { (x, y) -> x to (y + x * .125f) })
        val axes = listOf(KeyAxis(open, Floats.values(0f, 1f)))
        val geometry = KeyGrid(axes, listOf(KeyCell(Ints.values(1), posed), KeyCell(Ints.values(0), rest)))
        val limits = listOf(BlendLimit(open, listOf(BlendLimitPoint(0f, 1f), BlendLimitPoint(1f, 0f))))
        val shapes = listOf(BlendBinding(vowel, Floats.values(-1f, 0f, 1f), 1,
            listOf(ShapePose(rest), null, ShapePose(posed, .5f)), limits))

        val result = motion.evaluate(Input(geometry, shapes), channels)

        val stroke = MouthOutlineStroke(columns, 0, 1.5f)
        val neutral = stroke.parentPositions(frame)
        val expected = stroke.delta(frame, neutral) { x, y -> x to (y + x * .125f) }
        assertContentEquals(intArrayOf(1), result.geometry.cells.first().coordinate.shared())
        assertContentEquals(expected, result.geometry.cells.first().form.deltas.shared())
        assertContentEquals(FloatArray(neutral.size), result.geometry.cells.last().form.deltas.shared())
        val blend = result.shapes.single()
        assertEquals(limits, blend.limits)
        assertEquals(.2f, blend.shapes[0]?.opacity)
        assertNull(blend.shapes[1])
        assertEquals(.4f, blend.shapes[2]?.opacity)
        assertContentEquals(expected, blend.shapes[2]?.deltas?.shared())
    }

    @Test
    fun `incomplete centerline samples cannot produce a grid`() {
        val truncated = PathPose(motion.sourcePath.dropLast(1))
        val geometry = KeyGrid(emptyList(), listOf(KeyCell(Ints.Empty, truncated)))
        assertFailsWith<IllegalArgumentException> { motion.geometry(geometry) }
    }
}
