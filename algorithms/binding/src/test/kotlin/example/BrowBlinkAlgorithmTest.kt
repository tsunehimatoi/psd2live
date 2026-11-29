package example

import io.github.psd2live.algorithms.binding.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*
import org.umamo.runtime.model.ParameterId
import kotlin.test.*

class BrowBlinkAlgorithmTest {
    private val targetId = "brow"
    private val openId = "ParamEyeLOpen"
    private val config = buildJsonObject { put("scaffold", "structure"); put("base", "fitted") }
    private val targets = listOf(ModifierTarget("mesh", targetId))
    private val blink = RigModifierInstance("blink", "brow.blink", 2, targets, config = config)

    private fun fixture(maxOpen: Float, wideFlag: Boolean? = null): Pair<RigIR, ModifierAlgorithmContext> {
        val raw = ScaffoldMesh.RawMesh(floatArrayOf(20f, 10f, 35f, 11f, 24f, 14f),
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2))
        val frame = Bounds(0f, 0f, 100f, 100f)
        val fit = BrowFit(Side.LEFT, 20f, 10f, 1f, 0f, 15f, List(BrowFit.SAMPLES) { 0f })
        val eye = BrowShapeInputs.Eye(.5f, 12f)
        val grid = BrowRig(fit, .5f * 12f * .45f, BrowOptions()).grid(raw.rigPositions, frame,
            ParameterId("ParamBrowLY"), ParameterId("ParamBrowLAngle"))
        val offsets = KeyGrid(grid.axes.map { KeyAxis(it.parameterId.raw, Floats.wrap(it.keys)) } +
            KeyAxis("Expression", Floats.values(0f, 1f)), (0..1).flatMap { expression ->
                grid.cells.map { cell -> KeyCell(Ints.wrap(cell.coordinate + expression),
                    MeshOffsets(Floats.wrap(FloatArray(raw.rigPositions.size) { i ->
                        cell.form.positionDeltas[i] + expression * .2f
                    }))) }
            })
        val mesh = Mesh(targetId, "Brow", null, geometry = MeshGeometry(Floats.wrap(raw.rigPositions),
            Floats.wrap(raw.atlasUvs), Ints.wrap(raw.triangles)), offsets = offsets)
        val encoded = BrowShapeInputs(List(6) { "Brow" }, "Brows", mapOf(mesh.id to
            BrowShapeInputs.Target(fit, eye, null, frame, raw)), "eyes").encode()
        val context = ModifierAlgorithmContext(JsonObject(encoded.values + ("carrier_names" to
            buildJsonObject { put(mesh.id, "Brow motion") })), encoded.resources).withUpstream(listOf(
            ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure"),
            ModifierUpstreamCapability("brow/fitted", "brow/fitted", 2, targets, "fitted", config),
            ModifierUpstreamCapability("eye/fitted", "eye", 1, targets, "eyes", buildJsonObject {
                config.forEach { (key, value) -> put(key, value) }
                wideFlag?.let { put("wide", it) }
            }),
        ))
        val source = RigIR(Canvas(100f, 100f), listOf(
            Parameter("ParamBrowLY", "Height", -1f, 1f, 0f),
            Parameter("Expression", "Expression", 0f, 1f, 0f),
            Parameter(openId, "Open", 0f, maxOpen, 1f)), meshes = listOf(mesh))
        return source to context
    }

    @Test fun additionalAuthoredAxisSurvivesBlinkWithFoldedWideEyes() {
        val (source, context) = fixture(maxOpen = 2f)
        val mesh = source.meshes.single()
        val offsets = assertNotNull(mesh.offsets)
        val shape = RigModifierInstance("shape", "brow.shape", 2, targets, config = config)
        val shaped = BrowShapeAlgorithm().changes(ModifierEvaluationInput(source,
            ModifierAlgorithmContext(JsonObject(context.values - "carrier_names"), context.resources, context.upstream)), shape) {}.apply(source)
        val angleAxis = assertNotNull(shaped.meshes.single().offsets).axes.indexOfFirst { it.parameter == "ParamBrowLAngle" }
        assertTrue(angleAxis >= 0, "New angle motion must survive composition with an existing expression axis")
        val angleCells = shaped.meshes.single().offsets!!.cells
        assertTrue(angleCells.map { it.form.deltas }.distinct().size > offsets.cells.map { it.form.deltas }.distinct().size)
        val blinkContext = context.withUpstream(context.upstream +
            ModifierUpstreamCapability("brow.shape", "brow.shape", 2, targets, "shape", config))
        val result = BrowBlinkAlgorithm().changes(ModifierEvaluationInput(shaped, blinkContext), blink) {}.apply(shaped)
        val updated = result.meshes.single()
        assertEquals(mesh.geometry, updated.geometry)
        // Both expression slices must survive, with the same authored separation.
        val actual = assertNotNull(updated.offsets)
        val expressionAxis = actual.axes.indexOfFirst { it.parameter == "Expression" }
        assertTrue(expressionAxis >= 0)
        for (cell in actual.cells.filter { it.coordinate[expressionAxis] == 0 }) {
            val partner = actual.cells.single { other -> actual.axes.indices.all { axis ->
                other.coordinate[axis] == if (axis == expressionAxis) 1 else cell.coordinate[axis]
            } }
            for (i in 0 until cell.form.deltas.size)
                assertEquals(.2f, partner.form.deltas[i] - cell.form.deltas[i], 1e-5f)
        }
        assertTrue(updated != mesh)
    }

    @Test fun openingKeysMatchTheBuiltParameterRange() {
        // A folded provider can omit an explicit wide capability or request widening that produces no range change.
        for ((maxOpen, wideFlag) in listOf(2f to null, 1f to true, 1.5f to true, 1.0015f to true)) {
            val (source, context) = fixture(maxOpen, wideFlag)
            val result = BrowBlinkAlgorithm().changes(ModifierEvaluationInput(source, context), blink) {}.apply(source)
            assertEquals(source.parameters, result.parameters)
            val grid = assertNotNull(result.meshes.single().offsets)
            val openAxis = grid.axes.single { it.parameter == openId }
            val expected = if (maxOpen == 1f) Floats.values(0f, 1f) else Floats.values(0f, 1f, maxOpen)
            assertEquals(expected, openAxis.keys)
            assertTrue(grid.cells.map { it.form.deltas }.distinct().size > source.meshes.single().offsets!!.cells.size)
        }
    }

    @Test fun invalidOpeningReportsTheTargetAndParameterContract() {
        val (source, context) = fixture(maxOpen = 3f)
        val failure = assertFailsWith<IllegalArgumentException> {
            BrowBlinkAlgorithm().changes(ModifierEvaluationInput(source, context), blink) {}
        }
        val message = assertNotNull(failure.message)
        assertContains(message, targetId)
        assertContains(message, openId)
        assertContains(message, "max=3.0")
    }
}
