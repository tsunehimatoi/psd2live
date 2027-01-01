/**
 * Verifies RigPhysicsEdit validation relaxations (large counts, zero segments,
 * degenerate/inverted normalization, duplicate links) and JSON round-trip behavior.
 */
package io.github.psd2live.algorithms.physics

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RigPhysicsValidationTest {

    @Test
    fun acceptsMoreThan16InputsOutputsAndSegments() {
        val inputs = (1..20).map { PhysicsInput("ParamIn$it", weight = 50f) }
        val outputs = (1..24).map { PhysicsOutput("ParamOut$it", vertex = ((it - 1) % 20) + 1) }
        val segments = List(20) { PhysicsSegment(length = 5f) }

        val setting = RigPhysicsEdit("PhysicsMany", "Many", inputs, outputs, segments)
        assertEquals(20, setting.inputs.size)
        assertEquals(24, setting.outputs.size)
        assertEquals(20, setting.segments.size)
    }

    @Test
    fun acceptsZeroSegmentsAndOutOfRangeOutputVertex() {
        val anchorOnly = RigPhysicsEdit(
            id = "PhysicsAnchorOnly",
            name = "Anchor only",
            inputs = listOf(PhysicsInput("ParamIn")),
            outputs = listOf(PhysicsOutput("ParamOut", vertex = 3)),
            segments = emptyList(),
        )
        assertTrue(anchorOnly.segments.isEmpty())
        assertEquals(3, anchorOnly.outputs.single().vertex)
        assertEquals(anchorOnly, anchorOnly.withTotalLength(10f))
        assertEquals(1, anchorOnly.withSegmentCount(1).segments.size)

        val shortStrand = RigPhysicsEdit(
            id = "PhysicsShort",
            name = "Short",
            outputs = listOf(
                PhysicsOutput("ParamA", vertex = 1),
                PhysicsOutput("ParamB", vertex = 5),
            ),
            segments = List(2) { PhysicsSegment() },
        )
        val moved = shortStrand.withSegmentMoved(0, 1)
        assertEquals(2, moved.outputs[0].vertex)
        assertEquals(5, moved.outputs[1].vertex)
    }

    @Test
    fun acceptsDegenerateAndInvertedNormalizationRanges() {
        val zero = PhysicsNormalization(0f, 0f, 0f, 0f, 0f, 0f)
        assertEquals(0f, zero.positionMin)
        assertEquals(0f, zero.angleMax)

        val inverted = PhysicsNormalization(10f, 0f, -10f, 15f, 5f, -15f)
        assertEquals(10f, inverted.positionMin)
        assertEquals(-15f, inverted.angleMax)

        assertFailsWith<IllegalArgumentException> {
            PhysicsNormalization(positionMin = Float.NaN)
        }
    }

    @Test
    fun acceptsDuplicateLinkParametersAndUnclampedWeights() {
        val setting = RigPhysicsEdit(
            id = "PhysicsDup",
            name = "Duplicate links",
            inputs = listOf(
                PhysicsInput("ParamAngleX", weight = 60f, type = PhysicsSourceType.X),
                PhysicsInput("ParamAngleX", weight = 120f, type = PhysicsSourceType.ANGLE),
            ),
            outputs = listOf(
                PhysicsOutput("ParamHair", vertex = 1, weight = 150f),
                PhysicsOutput("ParamHair", vertex = 2, weight = 50f),
            ),
            segments = List(2) { PhysicsSegment() },
        )
        assertEquals(2, setting.inputs.size)
        assertEquals(2, setting.outputs.size)
    }

    @Test
    fun fromJsonPreservesExplicitSegmentsWithOutOfRangeOutputVertex() {
        val original = RigPhysicsEdit(
            id = "PhysicsOutOfRange",
            name = "Short strand with deeper output",
            inputs = listOf(PhysicsInput("ParamIn")),
            outputs = listOf(PhysicsOutput("ParamOut", vertex = 3)),
            segments = listOf(PhysicsSegment(length = 10f), PhysicsSegment(length = 12f)),
        )
        val roundTripped = RigPhysicsEdit.fromJson(original.toJson())
        assertEquals(2, roundTripped.segments.size)
        assertEquals(3, roundTripped.outputs.single().vertex)
        assertEquals(original, roundTripped)

        // Output-only interactive patch without explicit segments still extends the strand to cover the output.
        val patched = RigPhysicsEdit("PhysicsPatch", "Patch", segments = listOf(PhysicsSegment())).patched(
            buildJsonObject {
                putJsonArray("outputs") { add(PhysicsOutput("ParamOut", vertex = 3).toJson()) }
            },
        )
        assertEquals(3, patched.segments.size)
    }
}
