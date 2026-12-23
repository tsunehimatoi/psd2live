package example

import io.github.psd2live.algorithms.binding.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Verifies brow downstream bindings operate directly on incoming RigIR meshes rather than re-derived PSD raw meshes. */
class BrowIrDrivenBindingTest {
    private val targetId = "ArtMeshEyebrowL"
    private val config = buildJsonObject { put("scaffold", "structure"); put("base", "fitted") }
    private val targets = listOf(ModifierTarget("mesh", targetId))

    @Test
    fun browShapeBlinkAndSpringSucceedOnCustomOrShiftedIncomingMesh() {
        // Captured raw PSD mesh has 3 vertices and slightly different coordinates (simulating headSpace / mesher drift).
        val capturedRaw = ScaffoldMesh.RawMesh(
            floatArrayOf(20f, 10f, 35f, 11f, 24f, 14f),
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            intArrayOf(0, 1, 2),
        )
        // Actual incoming RigIR mesh has 4 vertices (different topology & slightly shifted positions).
        val incomingRigPositions = floatArrayOf(20.5f, 10.2f, 28f, 10.6f, 35.5f, 11.2f, 24.5f, 14.3f)
        val incomingUvs = floatArrayOf(0f, 0f, 0.5f, 0f, 1f, 0f, 0.3f, 1f)
        val incomingTris = intArrayOf(0, 1, 3, 1, 2, 3)

        val frame = Bounds(0f, 0f, 100f, 100f)
        val fit = BrowFit(Side.LEFT, 20f, 10f, 1f, 0f, 15f, List(BrowFit.SAMPLES) { 0f })
        val eye = BrowShapeInputs.Eye(.5f, 12f)
        val travel = .5f * 12f * .45f
        val baseOffsets = BrowRig(fit, travel, BrowOptions()).grid(incomingRigPositions, frame, "ParamBrowLY", "ParamBrowLAngle")
        val incomingMesh = Mesh(
            targetId,
            "Eyebrow L",
            parent = null,
            geometry = MeshGeometry(Floats.of(incomingRigPositions), Floats.of(incomingUvs), Ints.of(incomingTris)),
            offsets = baseOffsets,
        )

        val encoded = BrowShapeInputs(
            List(6) { "Brow" },
            "Brows",
            mapOf(targetId to BrowShapeInputs.Target(fit, eye, null, frame, capturedRaw)),
            "eyes",
        ).encode()
        val upstreamBase = listOf(
            ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure"),
            ModifierUpstreamCapability("brow/fitted", "brow/fitted", 2, targets, "fitted", config),
            ModifierUpstreamCapability("eye/fitted", "eye/fitted", 2, targets, "eyes", config),
        )
        val initialIr = RigIR(
            Canvas(100f, 100f),
            listOf(
                Parameter("ParamBrowLY", "Height", -1f, 1f, 0f),
                Parameter("ParamEyeLOpen", "Open", 0f, 1f, 1f),
            ),
            meshes = listOf(incomingMesh),
        )

        // 1. brow.shape succeeds on the 4-vertex incoming mesh despite 3-vertex capturedRaw.
        val shapeInstance = RigModifierInstance("shape", "brow.shape", 2, targets, config = config)
        val shapeCtx = ModifierAlgorithmContext(encoded.values, encoded.resources, upstreamBase)
        val afterShape = BrowShapeAlgorithm().changes(ModifierEvaluationInput(initialIr, shapeCtx), shapeInstance) {}.apply(initialIr)
        val shapedMesh = afterShape.meshes.single()
        assertEquals(8, shapedMesh.geometry!!.positions.size)
        assertTrue(shapedMesh.offsets!!.axes.any { it.parameter == "ParamBrowLAngle" })
        assertTrue(shapedMesh.shapes.any { it.parameter == "ParamBrowLX" })
        assertTrue(shapedMesh.shapes.any { it.parameter == "ParamBrowLForm" })
        assertTrue(shapedMesh.shapes.all { binding -> binding.shapes.filterNotNull().all { it.deltas.size == 8 } })

        // 2. brow.blink succeeds on the same 4-vertex incoming mesh.
        val blinkInstance = RigModifierInstance("blink", "brow.blink", 2, targets, config = config)
        val blinkCtx = ModifierAlgorithmContext(
            JsonObject(encoded.values + ("carrier_names" to buildJsonObject { put(targetId, "Brow blink") })),
            encoded.resources,
            upstreamBase + ModifierUpstreamCapability("brow.shape", "brow.shape", 2, targets, "shape", config),
        )
        val afterBlink = BrowBlinkAlgorithm().changes(ModifierEvaluationInput(afterShape, blinkCtx), blinkInstance) {}.apply(afterShape)
        val blinkedMesh = afterBlink.meshes.single()
        assertEquals(8, blinkedMesh.geometry!!.positions.size)
        assertTrue(blinkedMesh.offsets!!.axes.any { it.parameter == "ParamEyeLOpen" })

        // 3. brow.spring succeeds on the 4-vertex mesh even with mismatched capturedRaw.
        val springInstance = RigModifierInstance("spring", "brow.spring", 2, targets, config = config)
        val springEncoded = BrowSpringInputs(
            mapOf(Side.LEFT to "Brow L Spring", Side.RIGHT to "Brow R Spring"),
            mapOf(Side.LEFT to "Brow L Physics", Side.RIGHT to "Brow R Physics"),
            "Physics",
            mapOf(targetId to BrowSpringInputs.Target(fit, BrowSpringInputs.Eye(.5f, 12f), frame, capturedRaw, emptyList(), 10f, 1f)),
            "eyes",
            "shape",
        ).encode()
        val springCtx = ModifierAlgorithmContext(
            springEncoded.values,
            springEncoded.resources,
            blinkCtx.upstream + ModifierUpstreamCapability("brow.blink", "brow.blink", 2, targets, "blink", config),
        )
        val afterSpring = BrowSpringAlgorithm().changes(ModifierEvaluationInput(afterBlink, springCtx), springInstance) {}.apply(afterBlink)
        val sprungMesh = afterSpring.meshes.single()
        assertTrue(sprungMesh.shapes.any { it.parameter == "ParamBrowLSpring" })
        assertTrue(sprungMesh.shapes.single { it.parameter == "ParamBrowLSpring" }.shapes.filterNotNull().all { it.deltas.size == 8 })
    }
}
