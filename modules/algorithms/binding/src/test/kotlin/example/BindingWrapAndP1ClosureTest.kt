/**
 * Verifies BindingWrap ancestor detection and lossless wrapping, plus live landmark
 * responsiveness and Cubism lowering parity for mouth and neck binding algorithms.
 */
package example

import io.github.psd2live.algorithms.binding.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.*

class BindingWrapAndP1ClosureTest {

    private fun identityWarp(id: String, parent: String?, left: Float, top: Float, width: Float, height: Float): Deformer.Warp {
        val points = FloatArray(4 * 2)
        // 1x1 warp: (0,0), (1,0), (0,1), (1,1)
        points[0] = left; points[1] = top
        points[2] = left + width; points[3] = top
        points[4] = left; points[5] = top + height
        points[6] = left + width; points[7] = top + height
        return Deformer.Warp(
            id = id,
            name = id,
            parent = parent,
            part = null,
            rows = 1,
            columns = 1,
            bilinear = true,
            lattice = KeyGrid(emptyList(), listOf(KeyCell(Ints.Empty, LatticePoints(Floats.wrap(points))))),
        )
    }

    @Test
    fun bindingWrapDetectsAncestorsPrefixesAndWrapsLosslesslyBetweenCurrentParent() {
        val root = identityWarp("DeformHeadContainer", null, 0f, 0f, 100f, 100f)
        val mouthShape = identityWarp("DeformMouthShapeBoth", root.id, 0.2f, 0.5f, 0.6f, 0.3f)
        val userWrap = identityWarp("UserCustomWarp", mouthShape.id, 0.1f, 0.1f, 0.8f, 0.8f)
        val mesh = Mesh(
            id = "mouth_mesh",
            name = "Mouth",
            parent = userWrap.id,
            geometry = MeshGeometry(
                positions = Floats.values(0.2f, 0.2f, 0.8f, 0.2f, 0.5f, 0.8f),
                uvs = Floats.values(0f, 0f, 1f, 0f, 0.5f, 1f),
                indices = Ints.values(0, 1, 2),
            ),
            offsets = null,
        )
        val model = RigIR(Canvas(100f, 100f), emptyList(), deformers = listOf(root, mouthShape, userWrap), meshes = listOf(mesh))
        val parents = model.deformers.associate { it.id to it.parent }

        assertTrue(BindingWrap.hasAncestor(model, mesh.parent, root.id))
        assertTrue(BindingWrap.hasAncestor(model, mesh.parent, mouthShape.id))
        assertTrue(BindingWrap.hasAncestor(model, mesh.parent, userWrap.id))
        assertTrue(BindingWrap.hasAncestor(model, mesh.parent, null))
        assertFalse(BindingWrap.hasAncestor(model, mesh.parent, "DeformNonExistent"))
        assertTrue(BindingWrap.hasAncestorWithPrefix(parents, mesh.parent, "DeformMouthShape"))
        assertFalse(MouthOutlineOwner.headOnMesh(parents, mesh.parent))

        // Cycle safety
        val cyclic = mapOf("a" to "b", "b" to "a")
        assertFalse(BindingWrap.hasAncestor(cyclic, "a", "c"))
        assertFalse(BindingWrap.hasAncestorWithPrefix(cyclic, "a", "DeformMouthShape"))

        // wrapBetween inserts wrapper cleanly between mesh and its CURRENT parent (userWrap), preserving userWrap!
        val canonicalWrapper = identityWarp("NewCarrier", mouthShape.id, 0.05f, 0.05f, 0.9f, 0.9f)
        val (carriedMesh, positionedWrapper) = BindingWrap.wrapBetween(
            model = model,
            target = mesh,
            wrapperDeformer = canonicalWrapper,
            anchor = mouthShape.id,
        )
        assertEquals(userWrap.id, positionedWrapper.parent, "Wrapper must sit under mesh's current parent, not bypass it")
        assertEquals(positionedWrapper.id, carriedMesh.parent)

        val wrappedModel = model.copy(
            deformers = model.deformers + positionedWrapper,
            meshes = listOf(carriedMesh),
        )
        val beforeWorld = IrDeformationEvaluator.evaluate(model, emptyMap()).worldPositions.getValue(mesh.id)
        val afterWorld = IrDeformationEvaluator.evaluate(wrappedModel, emptyMap()).worldPositions.getValue(mesh.id)
        for (i in beforeWorld.indices) {
            assertEquals(beforeWorld[i], afterWorld[i], 0.05f, "World coord $i drifted after BindingWrap.wrapBetween")
        }
    }

    @Test
    fun mouthDepthSurvivesWrappedParentAndDefersHeadTurnLoweringWithCubismParity() {
        val frame = Bounds(0f, 0f, 100f, 100f)
        val root = identityWarp("HeadFrame", null, 0f, 0f, 100f, 100f)
        val wrapper = identityWarp("UpstreamWrapper", root.id, 0.1f, 0.2f, 0.8f, 0.6f)
        val raw = ScaffoldMesh.RawMesh(
            floatArrayOf(30f, 45f, 70f, 45f, 50f, 65f),
            floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f),
            intArrayOf(0, 1, 2),
        )
        val upper = List(MouthFit.SAMPLES) { -0.2f * sin(Math.PI.toFloat() * MouthFit.u(it)) }
        val lower = upper.map { -it }
        val fit = MouthFit(20f, 50f, 1f, 0f, 60f, upper, lower)
        val resource = ScaffoldMeshContext.capture(listOf(
            ScaffoldMeshContext.Material("tongue", "tongue", raw, ScaffoldMesh.Geometry.Zero),
        )).resources.getValue("source_meshes")

        val directPositions = Floats.wrap(FloatArray(raw.rigPositions.size) { i -> raw.rigPositions[i] / 100f })
        val directMesh = Mesh(
            "tongue", "Tongue", root.id,
            geometry = MeshGeometry(directPositions, Floats.wrap(raw.atlasUvs), Ints.wrap(raw.triangles)),
            offsets = null,
        )
        val baseModel = RigIR(
            Canvas(100f, 100f),
            listOf(
                Parameter("ParamMouthForm", "Form", -1f, 1f, 0f),
                Parameter("ParamMouthOpenY", "Open", 0f, 1f, 0f),
                Parameter("ParamAngleX", "AngleX", -30f, 30f, 0f),
                Parameter("ParamAngleY", "AngleY", -20f, 20f, 0f),
            ),
            deformers = listOf(root),
            meshes = listOf(directMesh),
        )
        val wrappedMesh = BindingWrap.carriedToWrapper(baseModel, directMesh, wrapper)
        val wrappedModel = baseModel.copy(deformers = listOf(root, wrapper), meshes = listOf(wrappedMesh))

        val targets = listOf(ModifierTarget("mesh", "tongue"))
        val mouthSource = MouthFittedInputs(
            source = MouthSourceContext(fit, MouthOptions(depth = true), null),
            chin = 0.7f,
            variant = null,
            closedMouth = false,
            separateInside = true,
            teethFade = 20f,
            layers = mapOf("tongue" to MouthFittedInputs.Layer(
                "TONGUE", null, "NONE", null, frame, Bounds(30f, 45f, 70f, 65f), 50f, 55f,
                opaque = true, clipped = false, preset = true,
            )),
            maskSources = emptyList(),
            sourceVertices = MouthFittedInputs.SourceVertices(
                resource,
                mapOf("tongue" to MouthFittedInputs.SourceVertexTarget("tongue", root.id)),
            ),
        ).encode()

        val scaffoldAliases = mapOf("shared/deformer:${root.id}" to root.id)
        val providers = listOf(
            ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure", outputAliases = scaffoldAliases),
            ModifierUpstreamCapability("mouth/fitted", "mouth/fitted", 2, targets, "mouth"),
            ModifierUpstreamCapability("face/legacy", "face/fitted", 1, targets, "face"),
        )
        val depthCtx = ModifierAlgorithmContext(
            buildJsonObject {
                put("schema", "mouth-depth/1")
                put("source", mouthSource.values)
                putJsonObject("interior") {
                    putJsonObject("tongue") { put("depth", 0.16f); put("shade", true) }
                }
            },
            mouthSource.resources,
            providers,
        )
        val instance = RigModifierInstance(
            "depth", MouthDepthAlgorithm.TYPE, MouthDepthAlgorithm.VERSION, targets,
            config = buildJsonObject {
                put("scaffold", "structure")
                put("base", "mouth")
                putJsonObject("dependencies") { put("face/legacy", "face") }
            },
        )

        val directOut = MouthDepthAlgorithm().changes(ModifierEvaluationInput(baseModel, depthCtx), instance) {}.apply(baseModel)
        val wrappedOut = MouthDepthAlgorithm().changes(ModifierEvaluationInput(wrappedModel, depthCtx), instance) {}.apply(wrappedModel)

        // Deferred lowering: zero mid-stack carrier warps injected!
        assertEquals(baseModel.deformers, directOut.deformers)
        assertEquals(wrappedModel.deformers, wrappedOut.deformers)
        assertTrue(directOut.meshes.single().shapes.any { it.parameter == "ParamAngleX" })
        assertTrue(wrappedOut.meshes.single().shapes.any { it.parameter == "ParamAngleX" })

        // Direct and wrapped outputs agree in world space AND agree with Cubism BlendShapeLowering!
        val pose = mapOf("ParamAngleX" to 24f, "ParamAngleY" to -14f, "ParamMouthOpenY" to 0.8f)
        val directWorld = IrDeformationEvaluator.evaluate(directOut, pose).worldPositions.getValue("tongue")
        val wrappedWorld = IrDeformationEvaluator.evaluate(wrappedOut, pose).worldPositions.getValue("tongue")
        val loweredDirect = BlendShapeLowering({ _, n -> "Turn $n" }).lawful(directOut)
        val loweredWorld = IrDeformationEvaluator.evaluate(loweredDirect, pose).worldPositions.getValue("tongue")
        for (i in directWorld.indices) {
            assertEquals(directWorld[i], wrappedWorld[i], 0.1f, "Wrapped mouth.depth diverged at coord $i")
            assertEquals(directWorld[i], loweredWorld[i], 0.15f, "Lowered Cubism mouth.depth diverged at coord $i")
        }
    }

    @Test
    fun mouthFittedJawAndNeckRespondLiveToAuthoringLandmarksWithExactLegacyFallback() {
        // 1. MouthFittedAlgorithm live MouthLandmark response + exact fallback
        val frame = Bounds(0f, 0f, 100f, 100f)
        val raw = ScaffoldMesh.RawMesh(
            floatArrayOf(30f, 45f, 70f, 45f, 50f, 65f),
            floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f),
            intArrayOf(0, 1, 2),
        )
        val normPos = Floats.wrap(FloatArray(raw.rigPositions.size) { raw.rigPositions[it] / 100f })
        val rootWarp = identityWarp("HeadFrame", null, 0f, 0f, 100f, 100f)
        val mesh = Mesh("mouth", "Mouth", rootWarp.id, geometry = MeshGeometry(normPos, Floats.wrap(raw.atlasUvs), Ints.wrap(raw.triangles)), offsets = null)
        val upper = List(MouthFit.SAMPLES) { -0.25f * sin(Math.PI.toFloat() * MouthFit.u(it)) }
        val lower = upper.map { -it }
        val fit = MouthFit(30f, 55f, 1f, 0f, 40f, upper, lower)
        val mouthInputs = MouthFittedInputs(
            source = MouthSourceContext(fit, MouthOptions(), null),
            chin = 0.7f,
            variant = null,
            closedMouth = false,
            separateInside = false,
            teethFade = 20f,
            layers = mapOf("mouth" to MouthFittedInputs.Layer(
                "MOUTH", null, "NONE", null, frame, Bounds(30f, 45f, 70f, 65f), 50f, 55f,
                opaque = true, clipped = false, preset = true, aperture = Bounds(30f, 45f, 70f, 65f),
            )),
            maskSources = listOf("mouth"),
        )
        val baseIr = RigIR(
            Canvas(100f, 100f),
            listOf(Parameter("ParamMouthForm", "Form", -1f, 1f, 0f), Parameter("ParamMouthOpenY", "Open", 0f, 1f, 0f)),
            deformers = listOf(rootWarp),
            meshes = listOf(mesh),
        )
        val matchingLm = MetaRigLandmarks(
            faceCenterX = 50f,
            faceCenterY = 50f,
            mouth = MouthLandmark(LandmarkRect(30f, 45f, 70f, 65f), 45f, 65f),
            meshes = listOf(MeshLandmark("mouth", "mouth", "MOUTH", "NONE", null, "HEAD", LandmarkRect(30f, 45f, 70f, 65f), 50f, 55f)),
        )
        val shiftedLm = matchingLm.copy(
            mouth = MouthLandmark(LandmarkRect(20f, 35f, 80f, 75f), 35f, 75f),
            meshes = listOf(MeshLandmark("mouth", "mouth", "MOUTH", "NONE", null, "HEAD", LandmarkRect(20f, 35f, 80f, 75f), 50f, 55f)),
        )
        val inst = RigModifierInstance("mouth", "mouth/fitted", 1, listOf(ModifierTarget("mesh", "mouth")))
        val legacyOut = MouthFittedAlgorithm().changes(baseIr, inst, mouthInputs.encode()) {}.apply(baseIr)
        val matchedOut = MouthFittedAlgorithm().changes(baseIr.copy(authoring = Authoring(landmarks = matchingLm)), inst, mouthInputs.encode()) {}.apply(baseIr)
        val shiftedOut = MouthFittedAlgorithm().changes(baseIr.copy(authoring = Authoring(landmarks = shiftedLm)), inst, mouthInputs.encode()) {}.apply(baseIr)

        assertEquals(legacyOut.meshes, matchedOut.meshes, "Matching landmarks must produce bit-for-bit parity with legacy fallback")
        val openPose = mapOf("ParamMouthForm" to 0.8f, "ParamMouthOpenY" to 0f)
        val baseWorld = IrDeformationEvaluator.evaluate(matchedOut, openPose).worldPositions.getValue("mouth")
        val shiftWorld = IrDeformationEvaluator.evaluate(shiftedOut, openPose).worldPositions.getValue("mouth")
        assertTrue(baseWorld.indices.maxOf { abs(baseWorld[it] - shiftWorld[it]) } > 0.5f,
            "MouthFittedAlgorithm must respond live to modified MouthLandmark")

        // 2. MouthJawAlgorithm live MouthLandmark response + exact fallback
        val jawGeo = MeshGeometry(
            Floats.values(10f, 50f, 90f, 50f, 50f, 90f),
            Floats.values(0f, 0f, 1f, 0f, 0.5f, 1f),
            Ints.values(0, 1, 2),
        )
        val jawMesh = Mesh("face", "Face", null, geometry = jawGeo, offsets = null)
        val jawSource = RigIR(
            Canvas(100f, 100f),
            listOf(Parameter("ParamMouthOpenY", "Open", 0f, 1f, 0f)),
            meshes = listOf(jawMesh),
        )
        val jawResource = ScaffoldMeshContext.capture(listOf(
            ScaffoldMeshContext.Material(
                "face", "src-face",
                ScaffoldMesh.RawMesh(jawGeo.positions.shared(), jawGeo.uvs.shared(), jawGeo.indices.shared()),
                ScaffoldMesh.Geometry.Zero,
            ),
        )).resources.getValue("source_meshes")
        val jawTargets = listOf(ModifierTarget("mesh", "face"))
        val jawCtx = ModifierAlgorithmContext(
            buildJsonObject {
                put("schema", "mouth-jaw/1")
                put("providers", buildJsonObject {})
                put("fit", JsonArray(listOf(30f, 50f, 1f, 0f, 40f, 0.5f).map(::JsonPrimitive)))
                put("chin", 1f)
                put("reach", 1f)
                put("targets", buildJsonObject {
                    put("face", buildJsonObject {
                        put("frame", JsonArray(listOf(0f, 0f, 100f, 100f).map(::JsonPrimitive)))
                        put("nose", false)
                        put("parent", JsonNull)
                    })
                })
            },
            mapOf("source_meshes" to jawResource),
            listOf(
                ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, jawTargets, "structure"),
                ModifierUpstreamCapability("mouth/fitted", "mouth/fitted", 2, jawTargets, "mouth"),
            ),
        )
        val jawInst = RigModifierInstance("jaw", MouthJawAlgorithm.TYPE, MouthJawAlgorithm.VERSION, jawTargets,
            config = buildJsonObject { put("scaffold", "structure"); put("base", "mouth") })
        val jawLegacy = MouthJawAlgorithm().changes(ModifierEvaluationInput(jawSource, jawCtx), jawInst) {}.apply(jawSource)
        val jawTallLm = MetaRigLandmarks(
            faceCenterX = 50f,
            faceCenterY = 50f,
            mouth = MouthLandmark(LandmarkRect(30f, 25f, 70f, 75f), 25f, 75f), // 2.5x taller opening -> 2.5x deeper jaw drop
        )
        val jawModIr = jawSource.copy(authoring = Authoring(landmarks = jawTallLm))
        val jawModInput = ModifierEvaluationInput(jawModIr, jawCtx)
        val jawModOut = MouthJawAlgorithm().changes(jawModInput, jawInst) {}.apply(jawModIr)
        assertTrue(ModifierReadKey("authoring", null) in jawModInput.reads().keys)
        val jawBaseWorld = IrDeformationEvaluator.evaluate(jawLegacy, mapOf("ParamMouthOpenY" to 1f)).worldPositions.getValue("face")
        val jawModWorld = IrDeformationEvaluator.evaluate(jawModOut, mapOf("ParamMouthOpenY" to 1f)).worldPositions.getValue("face")
        assertTrue(jawBaseWorld.indices.maxOf { abs(jawBaseWorld[it] - jawModWorld[it]) } > 0.02f,
            "MouthJawAlgorithm must respond live to modified MouthLandmark opening")

        // 2. NeckAlgorithm live landmark pivot & bounds response + exact fallback
        val neckPoints = floatArrayOf(12f, 20f, 22f, 40f, 12f, 60f)
        val neckUvs = floatArrayOf(0f, 0f, 1f, 0.5f, 0f, 1f)
        val neckTris = intArrayOf(0, 1, 2)
        val neckFrame = Bounds(0f, 0f, 60f, 100f)
        val neckBox = Bounds(10f, 20f, 24f, 60f)
        val neckGeo = MeshGeometry(Floats.values(0.2f, 0.2f, 0.36667f, 0.4f, 0.2f, 0.6f), Floats.wrap(neckUvs), Ints.wrap(neckTris))
        val neckMesh = Mesh("neck", "Neck", null, geometry = neckGeo, offsets = null)
        val neckIr = RigIR(Canvas(80f, 100f), listOf(Parameter(NeckAlgorithm.ANGLE_Z, "Head roll", -30f, 30f, 0f)), meshes = listOf(neckMesh))
        val neckTargets = listOf(ModifierTarget("mesh", "neck"))
        val neckInst = RigModifierInstance("neck-tilt", NeckAlgorithm.TYPE, NeckAlgorithm.VERSION, neckTargets)
        val neckCtx = NeckInputs(
            18f, 15f, neckBox, listOf("neck"),
            mapOf("neck" to NeckInputs.Target("raw-neck", neckBox, neckFrame, null, false)),
        ).encode(ScaffoldMeshContext.capture(listOf(
            ScaffoldMeshContext.Material("raw-neck", "src-neck", ScaffoldMesh.RawMesh(neckPoints, neckUvs, neckTris), ScaffoldMesh.Geometry.Zero),
        ))).withUpstream(listOf(
            ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, neckTargets, "structure"),
            ModifierUpstreamCapability("face/legacy", "face/fitted", 1, neckTargets, "head"),
        ))

        val neckLegacy = NeckAlgorithm().changes(ModifierEvaluationInput(neckIr, neckCtx), neckInst) {}.apply(neckIr)
        val neckModLm = MetaRigLandmarks(
            faceCenterX = 48f,
            faceCenterY = 15f,
            mouth = MouthLandmark(LandmarkRect(40f, 0f, 56f, 10f), 0f, 10f),
            meshes = listOf(MeshLandmark("neck", "src-neck", "NECK", "NONE", null, "BODY", LandmarkRect(10f, 15f, 24f, 75f), 17f, 45f)),
        )
        val neckModIr = neckIr.copy(authoring = Authoring(landmarks = neckModLm))
        val neckModInput = ModifierEvaluationInput(neckModIr, neckCtx)
        val neckModOut = NeckAlgorithm().changes(neckModInput, neckInst) {}.apply(neckModIr)
        assertTrue(ModifierReadKey("authoring", null) in neckModInput.reads().keys)

        val tiltPose = mapOf(NeckAlgorithm.ANGLE_Z to 30f)
        val neckBasePos = IrDeformationEvaluator.evaluate(neckLegacy, tiltPose).worldPositions.getValue("neck")
        val neckModPos = IrDeformationEvaluator.evaluate(neckModOut, tiltPose).worldPositions.getValue("neck")
        assertTrue(neckBasePos.indices.maxOf { abs(neckBasePos[it] - neckModPos[it]) } > 0.1f,
            "NeckAlgorithm must respond live to modified MetaRigLandmarks pivot and neck bounds")
    }

    @Test
    fun mouthVowelRespondsLiveToLandmarksAndSurvivesWrappedParent() {
        val frame = Bounds(0f, 0f, 100f, 100f)
        val root = identityWarp("HeadFrame", null, 0f, 0f, 100f, 100f)
        val wrapper = identityWarp("UpstreamVowelWrapper", root.id, 0.1f, 0.1f, 0.8f, 0.8f)
        val raw = ScaffoldMesh.RawMesh(
            floatArrayOf(30f, 45f, 70f, 45f, 50f, 65f),
            floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f),
            intArrayOf(0, 1, 2),
        )
        val upper = List(MouthFit.SAMPLES) { -0.25f * sin(Math.PI.toFloat() * MouthFit.u(it)) }
        val lower = upper.map { -it }
        val fit = MouthFit(30f, 55f, 1f, 0f, 40f, upper, lower)
        val resource = ScaffoldMeshContext.capture(listOf(
            ScaffoldMeshContext.Material("mouth", "mouth", raw, ScaffoldMesh.Geometry.Zero),
        )).resources.getValue("source_meshes")

        val mouthOptions = MouthOptions(vowels = true)
        val fittedGrid = MouthRig(fit, mouthOptions).grid(raw.rigPositions, frame, "ParamMouthForm", "ParamMouthOpenY", MouthRig.Follow.INSIDE, 0.7f)
        val directPositions = Floats.wrap(FloatArray(raw.rigPositions.size) { raw.rigPositions[it] / 100f })
        val directMesh = Mesh(
            "mouth", "Mouth", root.id,
            geometry = MeshGeometry(directPositions, Floats.wrap(raw.atlasUvs), Ints.wrap(raw.triangles)),
            offsets = fittedGrid,
        )
        val baseModel = RigIR(
            Canvas(100f, 100f),
            listOf(
                Parameter("ParamMouthForm", "Form", -1f, 1f, 0f),
                Parameter("ParamMouthOpenY", "Open", 0f, 1f, 0f),
            ),
            deformers = listOf(root),
            meshes = listOf(directMesh),
        )
        val wrappedMesh = BindingWrap.carriedToWrapper(baseModel, directMesh, wrapper)
        val wrappedModel = baseModel.copy(deformers = listOf(root, wrapper), meshes = listOf(wrappedMesh))

        val targets = listOf(ModifierTarget("mesh", "mouth"))
        val mouthSource = MouthFittedInputs(
            source = MouthSourceContext(fit, mouthOptions, null),
            chin = 0.7f,
            variant = null,
            closedMouth = false,
            separateInside = false,
            teethFade = 20f,
            layers = mapOf("mouth" to MouthFittedInputs.Layer(
                "MOUTH", null, "NONE", null, frame, Bounds(30f, 45f, 70f, 65f), 50f, 55f,
                opaque = true, clipped = false, preset = true, aperture = Bounds(30f, 45f, 70f, 65f),
            )),
            maskSources = listOf("mouth"),
            sourceVertices = MouthFittedInputs.SourceVertices(
                resource,
                mapOf("mouth" to MouthFittedInputs.SourceVertexTarget("mouth", root.id)),
            ),
        ).encode()

        val scaffoldAliases = mapOf("shared/deformer:${root.id}" to root.id)
        val providers = listOf(
            ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure", outputAliases = scaffoldAliases),
            ModifierUpstreamCapability("mouth/fitted", "mouth/fitted", 2, targets, "mouth",
                config = buildJsonObject { put("scaffold", "structure") }),
        )
        val vowelNames = MouthRig.VOWELS.associate { (label, id) -> id to label.toString() }
        val vowelCtx = MouthVowelAlgorithm.context(
            mouthSource,
            mapOf("mouth" to MouthRig.Follow.INSIDE),
            vowelNames,
            "Mouth",
        ).withUpstream(providers)
        val instance = RigModifierInstance(
            "vowels", MouthVowelAlgorithm.TYPE, MouthVowelAlgorithm.VERSION, targets,
            config = buildJsonObject { put("scaffold", "structure"); put("base", "mouth") },
        )

        val matchingLm = MetaRigLandmarks(
            faceCenterX = 50f,
            faceCenterY = 50f,
            mouth = MouthLandmark(LandmarkRect(30f, 45f, 70f, 65f), 45f, 65f),
        )
        val shiftedLm = matchingLm.copy(
            mouth = MouthLandmark(LandmarkRect(15f, 30f, 85f, 80f), 30f, 80f),
        )

        val legacyOut = MouthVowelAlgorithm().changes(ModifierEvaluationInput(baseModel, vowelCtx), instance) {}.apply(baseModel)
        val matchedIr = baseModel.copy(authoring = Authoring(landmarks = matchingLm))
        val matchedOut = MouthVowelAlgorithm().changes(ModifierEvaluationInput(matchedIr, vowelCtx), instance) {}.apply(matchedIr)
        assertEquals(legacyOut.meshes, matchedOut.meshes, "Matching landmarks must preserve bit-for-bit MouthVowel parity")

        val shiftedIr = baseModel.copy(authoring = Authoring(landmarks = shiftedLm))
        val shiftedInput = ModifierEvaluationInput(shiftedIr, vowelCtx)
        val shiftedOut = MouthVowelAlgorithm().changes(shiftedInput, instance) {}.apply(shiftedIr)
        assertTrue(ModifierReadKey("authoring", null) in shiftedInput.reads().keys)

        val vowelPose = mapOf("ParamA" to 1f, "ParamO" to 0.5f)
        val baseWorld = IrDeformationEvaluator.evaluate(matchedOut, vowelPose).worldPositions.getValue("mouth")
        val shiftedWorld = IrDeformationEvaluator.evaluate(shiftedOut, vowelPose).worldPositions.getValue("mouth")
        assertTrue(
            baseWorld.indices.maxOf { abs(baseWorld[it] - shiftedWorld[it]) } > 0.5f,
            "MouthVowelAlgorithm must respond live to modified MouthLandmark",
        )

        val wrappedOut = MouthVowelAlgorithm().changes(ModifierEvaluationInput(wrappedModel, vowelCtx), instance) {}.apply(wrappedModel)
        val wrappedWorld = IrDeformationEvaluator.evaluate(wrappedOut, vowelPose).worldPositions.getValue("mouth")
        for (i in baseWorld.indices) {
            assertEquals(baseWorld[i], wrappedWorld[i], 0.1f, "Wrapped MouthVowelAlgorithm diverged at coord $i")
        }
    }
}
