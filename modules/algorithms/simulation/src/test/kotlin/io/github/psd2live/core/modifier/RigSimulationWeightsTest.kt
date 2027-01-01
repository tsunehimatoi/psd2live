/**
 * Verifies [RigSimulationWeights] spatial resampling, legacy vertex-drift recovery, hair-island pins, and authored precedence.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*
import kotlin.test.*

class RigSimulationWeightsTest {
    private fun gridMesh(id: String, cols: Int, rows: Int): Mesh {
        val count = cols * rows
        val positions = FloatArray(count * 2)
        val uvs = FloatArray(count * 2)
        var k = 0
        for (r in 0 until rows) {
            val y = r.toFloat() / (rows - 1).coerceAtLeast(1)
            for (c in 0 until cols) {
                val x = c.toFloat() / (cols - 1).coerceAtLeast(1)
                positions[k] = x * 100f
                positions[k + 1] = y * 200f
                uvs[k] = x
                uvs[k + 1] = y
                k += 2
            }
        }
        val tris = ArrayList<Int>()
        for (r in 0 until rows - 1) for (c in 0 until cols - 1) {
            val a = r * cols + c
            val b = a + 1
            val d = a + cols
            val e = d + 1
            tris += listOf(a, d, b, b, d, e)
        }
        return Mesh(id, id, null, geometry = MeshGeometry(Floats.of(positions), Floats.of(uvs), Ints.of(tris.toIntArray())), offsets = null)
    }

    @Test
    fun spatialResamplingPreservesWeightDistributionAcrossVertexCountDrift() {
        val oldMesh = gridMesh("ArtMeshBottomwear", 4, 4) // 16 vertices
        val oldPositions = oldMesh.geometry!!.positions.shared()
        val oldRest = RigSimulationWeights.normalizedRestPositions(oldPositions)
        val oldPin = FloatArray(16) { v -> if (oldRest[v * 2 + 1] < 0.35f) 1f else 0f }

        val newMesh = gridMesh("ArtMeshBottomwear", 7, 9) // 63 vertices
        val rig = RigIR(Canvas(500f, 500f), emptyList(), meshes = listOf(newMesh))
        val config = buildJsonObject {
            put("kind", "cloth")
            putJsonArray("targets") { add("ArtMeshBottomwear") }
            putJsonArray("automatic_weights") {
                addJsonObject {
                    put("op", "vertex_group_put")
                    put("target", "mesh:ArtMeshBottomwear")
                    put("name", "preset_pin")
                    put("kind", "pin")
                    put("weights", JsonArray(oldPin.map(::JsonPrimitive)))
                    put(RigSimulationWeights.REST_POSITIONS_KEY, JsonArray(oldRest.map(::JsonPrimitive)))
                }
            }
        }

        val applied = RigSimulationWeights.apply(rig, config)
        val group = applied.authoring.vertexGroups.single { it.mesh == "ArtMeshBottomwear" && it.name == "preset_pin" }
        assertEquals(63, group.weights.size)
        // Top row (y = 0) stays pinned (~1.0), bottom row (y = 1) stays free (~0.0).
        for (c in 0 until 7) {
            assertTrue(group.weights[c] > 0.9f, "Top row vertex $c should stay pinned, got ${group.weights[c]}")
            assertTrue(group.weights[8 * 7 + c] < 0.1f, "Bottom row vertex $c should stay free, got ${group.weights[8 * 7 + c]}")
        }
    }

    @Test
    fun legacyBareWeightsRecoverDeterministicallyOnVertexCountDrift() {
        // Simulates opening an unseeded legacy archive whose skirt mesh drifted from 83 to 119 vertices.
        val driftedMesh = gridMesh("ArtMeshBottomwear", 7, 17) // 119 vertices
        val rig = RigIR(Canvas(500f, 500f), emptyList(), meshes = listOf(driftedMesh))
        val legacy83 = JsonArray(List(83) { JsonPrimitive(0.5f) })
        val config = buildJsonObject {
            put("kind", "cloth")
            putJsonArray("targets") { add("ArtMeshBottomwear") }
            putJsonArray("automatic_weights") {
                for ((name, kind) in listOf("preset_pin" to "pin", "preset_mass" to "mass", "preset_wind" to "wind")) {
                    addJsonObject {
                        put("op", "vertex_group_put")
                        put("target", "mesh:ArtMeshBottomwear")
                        put("name", name)
                        put("kind", kind)
                        put("weights", legacy83)
                    }
                }
            }
        }

        val applied = RigSimulationWeights.apply(rig, config)
        assertEquals(3, applied.authoring.vertexGroups.size)
        val pin = applied.authoring.vertexGroups.single { it.name == "preset_pin" }
        val mass = applied.authoring.vertexGroups.single { it.name == "preset_mass" }
        val wind = applied.authoring.vertexGroups.single { it.name == "preset_wind" }
        assertEquals(119, pin.weights.size)
        assertEquals(119, mass.weights.size)
        assertEquals(119, wind.weights.size)
        assertTrue(pin.weights[0] > 0.9f, "Top edge should be pinned")
        assertTrue(pin.weights[118] < 0.1f, "Hem edge should be free")
        assertTrue(wind.weights[118] > wind.weights[0], "Hem should catch more wind than waist")
        assertTrue(mass.weights[118] >= mass.weights[0])
    }

    @Test
    fun legacyHairFallbackComputesPerIslandRootToTipPins() {
        // Two disconnected hair strands with different vertical ranges.
        val positions = floatArrayOf(
            // Island A: y in [10, 50]
            0f, 10f, 10f, 10f, 5f, 50f,
            // Island B: y in [100, 200]
            40f, 100f, 50f, 100f, 45f, 200f,
        )
        val uvs = FloatArray(positions.size)
        val indices = intArrayOf(0, 1, 2, 3, 4, 5)
        val mesh = Mesh("ArtMeshBackHairL", "Hair", null, geometry = MeshGeometry(Floats.of(positions), Floats.of(uvs), Ints.of(indices)), offsets = null)
        val rig = RigIR(Canvas(500f, 500f), emptyList(), meshes = listOf(mesh))
        val config = buildJsonObject {
            put("kind", "hair")
            putJsonArray("targets") { add("ArtMeshBackHairL") }
            putJsonArray("automatic_weights") {
                addJsonObject {
                    put("op", "vertex_group_put")
                    put("target", "mesh:ArtMeshBackHairL")
                    put("name", "preset_pin")
                    put("kind", "pin")
                    put("weights", JsonArray(List(350) { JsonPrimitive(0.5f) }))
                }
            }
        }

        val applied = RigSimulationWeights.apply(rig, config)
        val pin = applied.authoring.vertexGroups.single()
        assertEquals(6, pin.weights.size)
        // Both island roots (0, 1 and 3, 4) are pinned; both tips (2 and 5) are free.
        assertEquals(1f, pin.weights[0], 1e-4f)
        assertEquals(0f, pin.weights[2], 1e-4f)
        assertEquals(1f, pin.weights[3], 1e-4f)
        assertEquals(0f, pin.weights[5], 1e-4f)
    }

    @Test
    fun authoredVertexGroupTakesPrecedenceOverAutomaticWeights() {
        val mesh = gridMesh("ArtMeshBottomwear", 3, 3)
        val authored = VertexGroup("preset_pin", "ArtMeshBottomwear", "pin", Floats.of(FloatArray(9) { 0.42f }))
        val rig = RigIR(Canvas(500f, 500f), emptyList(), meshes = listOf(mesh), authoring = Authoring(vertexGroups = listOf(authored)))
        val config = buildJsonObject {
            put("kind", "cloth")
            putJsonArray("targets") { add("ArtMeshBottomwear") }
            putJsonArray("automatic_weights") {
                addJsonObject {
                    put("op", "vertex_group_put")
                    put("target", "mesh:ArtMeshBottomwear")
                    put("name", "preset_pin")
                    put("kind", "pin")
                    put("weights", JsonArray(List(83) { JsonPrimitive(1f) }))
                }
            }
        }
        val applied = RigSimulationWeights.apply(rig, config)
        val group = applied.authoring.vertexGroups.single()
        assertEquals(0.42f, group.weights[0], 1e-6f)
    }
}
