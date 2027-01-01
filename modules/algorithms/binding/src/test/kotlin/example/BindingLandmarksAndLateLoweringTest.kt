/**
 * Verifies that brow and eye-highlight binding algorithms consume authoring landmarks,
 * register authoring read keys, and defer carrier warp creation to stack-end lowering.
 */
package example

import io.github.psd2live.algorithms.binding.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.test.*

class BindingLandmarksAndLateLoweringTest {
    private val browId = "ArtMeshBrowL"
    private val config = buildJsonObject { put("scaffold", "structure"); put("base", "fitted") }
    private val browTargets = listOf(ModifierTarget("mesh", browId))

    private fun browFixture(landmarks: MetaRigLandmarks? = null, extraDenseAxes: Boolean = false): Triple<RigIR, ModifierAlgorithmContext, ModifierAlgorithmContext> {
        val raw = ScaffoldMesh.RawMesh(
            floatArrayOf(20f, 10f, 35f, 11f, 24f, 14f),
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            intArrayOf(0, 1, 2),
        )
        val frame = Bounds(0f, 0f, 1f, 1f)
        val fit = BrowFit(Side.LEFT, 20f, 10f, 1f, 0f, 15f, List(BrowFit.SAMPLES) { 0f })
        val eye = BrowShapeInputs.Eye(0.5f, 12f)
        val travel = 0.5f * 12f * 0.45f
        val baseGrid = BrowRig(fit, travel, BrowOptions()).grid(raw.rigPositions, frame, "ParamBrowLY", "ParamBrowLAngle")
        val offsets = if (!extraDenseAxes) baseGrid else {
            val keys7 = Floats.wrap(FloatArray(7) { it / 6f })
            val axes = baseGrid.axes + listOf(
                KeyAxis("ParamExtraA", keys7),
                KeyAxis("ParamExtraB", keys7),
            )
            val cells = buildList {
                for (a in 0 until 7) for (b in 0 until 7) {
                    for (cell in baseGrid.cells) {
                        add(KeyCell(Ints.wrap(cell.coordinate.shared() + intArrayOf(a, b)), cell.form))
                    }
                }
            }
            KeyGrid(axes, cells)
        }
        val mesh = Mesh(
            browId,
            "Brow L",
            parent = null,
            geometry = MeshGeometry(Floats.wrap(raw.rigPositions), Floats.wrap(raw.atlasUvs), Ints.wrap(raw.triangles)),
            offsets = offsets,
        )
        val encoded = BrowShapeInputs(
            List(6) { "Brow" },
            "Brows",
            mapOf(browId to BrowShapeInputs.Target(fit, eye, null, frame, raw)),
            "eyes",
        ).encode()
        val upstream = listOf(
            ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, browTargets, "structure"),
            ModifierUpstreamCapability("brow/fitted", "brow/fitted", 2, browTargets, "fitted", config),
            ModifierUpstreamCapability("eye/fitted", "eye/fitted", 2, browTargets, "eyes", config),
        )
        val shapeCtx = ModifierAlgorithmContext(encoded.values, encoded.resources, upstream)
        val blinkCtx = ModifierAlgorithmContext(
            JsonObject(encoded.values + ("carrier_names" to buildJsonObject { put(browId, "Brow Blink Carrier") })),
            encoded.resources,
            upstream,
        )
        val extraParams = if (!extraDenseAxes) emptyList() else listOf(
            Parameter("ParamExtraA", "Extra A", 0f, 1f, 0f),
            Parameter("ParamExtraB", "Extra B", 0f, 1f, 0f),
        )
        val rig = RigIR(
            Canvas(100f, 100f),
            listOf(
                Parameter("ParamBrowLY", "Height", -1f, 1f, 0f),
                Parameter("ParamEyeLOpen", "Open", 0f, 1f, 1f),
            ) + extraParams,
            meshes = listOf(mesh),
            authoring = Authoring(landmarks = landmarks),
        )
        return Triple(rig, shapeCtx, blinkCtx)
    }

    @Test
    fun browAlgorithmsConsumeAuthoringLandmarksAndTrackAuthoringReadKey() {
        val shapeInstance = RigModifierInstance("shape", BrowShapeAlgorithm.TYPE, BrowShapeAlgorithm.VERSION, browTargets, config = config)
        val blinkInstance = RigModifierInstance("blink", BrowBlinkAlgorithm.TYPE, BrowBlinkAlgorithm.VERSION, browTargets, config = config)

        val (legacyRig, shapeCtx, blinkCtx) = browFixture(landmarks = null)
        val legacyInput = ModifierEvaluationInput(legacyRig, shapeCtx)
        val legacyShaped = BrowShapeAlgorithm().changes(legacyInput, shapeInstance) {}.apply(legacyRig)
        assertTrue(
            ModifierReadKey("authoring", null) in legacyInput.reads().keys,
            "Reading landmarks must register authoring in ModifierReadSet for automatic cache invalidation",
        )

        // Matching landmarks produce exact parity with legacy fallback
        val matchingLandmarks = MetaRigLandmarks(
            faceCenterX = 10f,
            faceCenterY = 30f,
            eyes = listOf(EyeLandmark("LEFT", whiteBounds = LandmarkRect(20f, 18f, 35f, 25f), centroidX = 27.5f, centroidY = 21.5f)),
            meshes = listOf(MeshLandmark(browId, "brow", "EYEBROW", "LEFT", null, "HEAD", LandmarkRect(20f, 10f, 35f, 14f), 27.5f, 12f)),
        )
        val (matchedRig, _, _) = browFixture(landmarks = matchingLandmarks)
        val matchedShaped = BrowShapeAlgorithm().changes(ModifierEvaluationInput(matchedRig, shapeCtx), shapeInstance) {}.apply(matchedRig)
        assertEquals(legacyShaped.meshes, matchedShaped.meshes, "Unmodified landmarks must keep exact parity with captured fit")

        // Modified landmarks (eye white 3x taller + brow landmark widened) drive larger brow travel & shape amplitude
        val modifiedLandmarks = matchingLandmarks.copy(
            eyes = listOf(EyeLandmark("LEFT", whiteBounds = LandmarkRect(20f, 10f, 35f, 31f), centroidX = 27.5f, centroidY = 20.5f)),
            meshes = listOf(MeshLandmark(browId, "brow", "EYEBROW", "LEFT", null, "HEAD", LandmarkRect(15f, 10f, 45f, 14f), 30f, 12f)),
        )
        val (modRig, _, _) = browFixture(landmarks = modifiedLandmarks)
        val modShaped = BrowShapeAlgorithm().changes(ModifierEvaluationInput(modRig, shapeCtx), shapeInstance) {}.apply(modRig)

        val shapePose = mapOf("ParamBrowLY" to 0f, "ParamBrowLAngle" to 1f, "ParamBrowLForm" to 1f)
        val basePos = IrDeformationEvaluator.evaluate(matchedShaped, shapePose).worldPositions.getValue(browId)
        val modPos = IrDeformationEvaluator.evaluate(modShaped, shapePose).worldPositions.getValue(browId)
        assertTrue(
            basePos.indices.maxOf { abs(basePos[it] - modPos[it]) } > 0.5f,
            "BrowShapeAlgorithm must reflect modified brow/eye landmarks",
        )

        // BrowBlinkAlgorithm also scales blink dip with modified EyeLandmark.whiteBounds height
        val blinkOnMatched = BrowBlinkAlgorithm().changes(ModifierEvaluationInput(matchedRig, blinkCtx), blinkInstance) {}.apply(matchedRig)
        val blinkOnMod = BrowBlinkAlgorithm().changes(ModifierEvaluationInput(modRig, blinkCtx), blinkInstance) {}.apply(modRig)
        val blinkPose = mapOf("ParamBrowLY" to 0f, "ParamEyeLOpen" to 0f)
        val blinkBasePos = IrDeformationEvaluator.evaluate(blinkOnMatched, blinkPose).worldPositions.getValue(browId)
        val blinkModPos = IrDeformationEvaluator.evaluate(blinkOnMod, blinkPose).worldPositions.getValue(browId)
        assertTrue(
            blinkBasePos.indices.maxOf { abs(blinkBasePos[it] - blinkModPos[it]) } > 0.5f,
            "BrowBlinkAlgorithm must scale blink dip with modified EyeLandmark.whiteBounds",
        )
    }

    @Test
    fun denseBrowBlinkDefersCarrierCreationToStackEndLowering() {
        val (denseRig, _, blinkCtx) = browFixture(extraDenseAxes = true)
        val blinkInstance = RigModifierInstance("blink", BrowBlinkAlgorithm.TYPE, BrowBlinkAlgorithm.VERSION, browTargets, config = config)

        // 3 * 7 * 7 = 147 cells, adding ParamEyeLOpen (2 keys) -> 294 cells > MESH_CELLS (256)
        val midIr = BrowBlinkAlgorithm().changes(ModifierEvaluationInput(denseRig, blinkCtx), blinkInstance) {}.apply(denseRig)
        assertTrue(midIr.deformers.isEmpty(), "Dense brow blink must defer carrier warp creation instead of injecting mid-stack carriers")
        assertTrue(midIr.meshes.single().shapes.any { it.parameter == "ParamEyeLOpen" })

        val loweredIr = BlendShapeLowering({ _, name -> "Carrier $name" }).lawful(midIr)
        assertTrue(loweredIr.deformers.isNotEmpty(), "Stack-end BlendShapeLowering must create the carrier warp cleanly")
        assertTrue(loweredIr.meshes.single().shapes.isEmpty())

        val pose = mapOf("ParamBrowLY" to 0.5f, "ParamEyeLOpen" to 0f, "ParamExtraA" to 0.5f, "ParamExtraB" to 0.5f)
        val nativePos = IrDeformationEvaluator.evaluate(midIr, pose).worldPositions.getValue(browId)
        val loweredPos = IrDeformationEvaluator.evaluate(loweredIr, pose).worldPositions.getValue(browId)
        for (i in nativePos.indices) {
            assertEquals(nativePos[i], loweredPos[i], 0.25f, "Coord $i diverged between native and lowered dense brow blink")
        }
    }

    @Test
    fun eyeHighlightRespondsLiveToIrisLandmarkWidthAndDefersLowering() {
        val geometry = MeshGeometry(
            positions = Floats.values(10f, 10f, 20f, 10f, 15f, 20f),
            uvs = Floats.values(0f, 0f, 1f, 0f, 0.5f, 1f),
            indices = Ints.values(0, 1, 2),
        )
        val headAxes = listOf(
            KeyAxis("ParamAngleX", Floats.values(-30f, 0f, 30f)),
            KeyAxis("ParamAngleY", Floats.values(-20f, 0f, 20f)),
        )
        val headDeformer = Deformer.Rotation(
            id = "HeadRot",
            name = "Head",
            parent = null,
            part = null,
            baseAngle = 0f,
            pivot = KeyGrid(
                headAxes,
                (0..2).flatMap { ix -> (0..2).map { iy -> KeyCell(Ints.values(ix, iy), Pivot(0f, 0f, 0f, 1f)) } },
            ),
        )
        val mesh = Mesh("hi_l", "Highlight L", "HeadRot", geometry = geometry, offsets = null)
        val targets = listOf(ModifierTarget("mesh", "hi_l"))
        val context = EyeHighlightInput.encode(
            mapOf(
                "hi_l" to EyeHighlightInput(
                    opening = "ParamEyeLOpen",
                    crease = 0.25f,
                    irisWidth = 40f,
                    width = 500f,
                    height = 500f,
                    parent = "HeadRot",
                    opacity = 1f,
                    automaticOpacity = true,
                ),
            ),
        ).withUpstream(
            listOf(
                ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure"),
                ModifierUpstreamCapability("eye/fitted", "eye/fitted", 2, targets, "eye_base"),
                ModifierUpstreamCapability("face/legacy", "face/fitted", 1, targets, "face_base"),
            ),
        )
        val instance = RigModifierInstance(
            id = "hi_mod",
            type = EyeHighlightAlgorithm.TYPE,
            version = EyeHighlightAlgorithm.VERSION,
            targets = targets,
            config = buildJsonObject {
                put("scaffold", "structure")
                put("base", "eye_base")
                putJsonObject("dependencies") { put("face/legacy", "face_base") }
            },
        )
        val baseIr = RigIR(
            canvas = Canvas(500f, 500f),
            parameters = listOf(
                Parameter("ParamEyeLOpen", "Open", 0f, 1f, 1f),
                Parameter("ParamAngleX", "Angle X", -30f, 30f, 0f),
                Parameter("ParamAngleY", "Angle Y", -20f, 20f, 0f),
            ),
            deformers = listOf(headDeformer),
            meshes = listOf(mesh),
        )
        val widenedLandmarks = MetaRigLandmarks(
            faceCenterX = 250f,
            faceCenterY = 250f,
            eyes = listOf(EyeLandmark("LEFT", irisBounds = LandmarkRect(100f, 100f, 180f, 180f))), // width 80f = 2x captured 40f
        )

        val baseOut = EyeHighlightAlgorithm().changes(ModifierEvaluationInput(baseIr, context), instance) {}.apply(baseIr)
        val wideIr = baseIr.copy(authoring = Authoring(landmarks = widenedLandmarks))
        val wideOut = EyeHighlightAlgorithm().changes(ModifierEvaluationInput(wideIr, context), instance) {}.apply(wideIr)

        // Highlight stays pure additive in Mesh.shapes mid-stack (no premature offsets fold)
        assertEquals(setOf("ParamAngleX", "ParamAngleY"), baseOut.meshes.single().shapes.map { it.parameter }.toSet())
        assertNull(baseOut.meshes.single().offsets)

        val baseDeltaX = baseOut.meshes.single().shapes.single { it.parameter == "ParamAngleX" }.shapes[2]!!.deltas[0]
        val wideDeltaX = wideOut.meshes.single().shapes.single { it.parameter == "ParamAngleX" }.shapes[2]!!.deltas[0]
        assertEquals(baseDeltaX * 2f, wideDeltaX, 1e-5f, "Highlight parallax must scale 2x when EyeLandmark.irisBounds width doubles")

        // Unmerged prior shape on ParamAngleX with different keys must be preserved (never silently dropped)
        val customPrior = BlendBinding(
            parameter = "ParamAngleX",
            keys = Floats.values(-30f, -10f, 0f, 30f),
            neutralIndex = 2,
            shapes = listOf(
                MeshShape(Floats.values(0.01f, 0f, 0.01f, 0f, 0.01f, 0f), 0f, 1f, Rgb.White, Rgb.Black),
                MeshShape(Floats.values(0.02f, 0f, 0.02f, 0f, 0.02f, 0f), 0f, 1f, Rgb.White, Rgb.Black),
                null,
                MeshShape(Floats.values(-0.01f, 0f, -0.01f, 0f, -0.01f, 0f), 0f, 1f, Rgb.White, Rgb.Black),
            ),
        )
        val irWithCustomPrior = baseIr.copy(meshes = listOf(mesh.copy(shapes = listOf(customPrior))))
        val preservedOut = EyeHighlightAlgorithm().changes(ModifierEvaluationInput(irWithCustomPrior, context), instance) {}.apply(irWithCustomPrior)
        val angleXShapes = preservedOut.meshes.single().shapes.filter { it.parameter == "ParamAngleX" }
        assertEquals(2, angleXShapes.size, "Incompatible prior shape on ParamAngleX must be preserved alongside highlight shape")
        assertTrue(angleXShapes.any { it.keys == customPrior.keys })
    }
}
