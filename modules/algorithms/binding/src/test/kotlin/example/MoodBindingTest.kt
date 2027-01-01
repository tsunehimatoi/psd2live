/** Verifies repeated [MoodBinding] evaluation replaces generated colors without duplicating parameters. */
package example

import io.github.psd2live.algorithms.binding.MoodBinding
import io.github.psd2live.format.model.*
import kotlin.test.*

class MoodBindingTest {
    @Test fun repeatedEvaluationReplacesGeneratedColorWithoutDuplicatingParametersOrTouchingOtherMeshes() {
        val cheek = Parameter("ParamCheek", "Cheek", 0f, 1f, 0f)
        val dynamic = Parameter("Hair", "Hair", -1f, 1f, 0f)
        val face = Mesh("Face", "Face", null, geometry = null, offsets = null)
        val untouched = face.copy(id = "Other")
        val source = RigIR(Canvas(1f, 1f), listOf(dynamic), meshes = listOf(face, untouched),
            parameterTree = listOf(ParameterNode.Group("ParamGroupFace", "Face", true, emptyList())))
        val kernel = MoodBinding({ _, _ -> error("No geometry to lower") })
        fun evaluate(input: RigIR, warmth: Float) = kernel.evaluate(input, listOf(cheek), mapOf(cheek.id to 0),
            setOf(dynamic.id), mapOf(face.id to MoodBinding.Influence(warmth, 0f, false)), true, false)
        val first = evaluate(source, .1f)
        val second = evaluate(first.source, .3f)
        assertEquals(listOf(cheek.id, dynamic.id), second.model.parameters.map { it.id })
        assertEquals(listOf(ParameterNode.Param(cheek.id)), (second.model.parameterTree.single() as ParameterNode.Group).children)
        val grid = second.model.meshes.first().channels[Channel.MULTIPLY_COLOR]!!
        assertEquals(.7f, (grid.cells.last().form as ChannelValue.Color).color.green, .00001f)
        assertSame(untouched, second.model.meshes.last())
        assertTrue(source.meshes.first().channels.isEmpty())
        assertEquals(listOf(dynamic), source.parameters)
    }
}
