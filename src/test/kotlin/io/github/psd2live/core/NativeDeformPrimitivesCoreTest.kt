package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.test.*

class NativeDeformPrimitivesCoreTest {

    private fun simpleQuadModel(id: String = "ArtMesh0", left: Float = 100f, top: Float = 100f, right: Float = 200f, bottom: Float = 140f): PuppetModel {
        val drawableId = DrawableId(id)
        val tileId = PuppetSourceAtlas.tileIdFor("layer:$id", PuppetSourceAtlas.SOURCE_ID_RAW)
        val mesh = DrawableMesh(
            positions = floatArrayOf(left, top, right, top, right, bottom, left, bottom),
            uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
            indices = intArrayOf(0, 1, 2, 0, 2, 3),
        )
        val drawable = Drawable(
            id = drawableId,
            name = id,
            parentDeformerId = null,
            blendMode = BlendMode.Normal,
            maskedBy = emptyList(),
            mesh = mesh,
            geometryGrid = null,
            drawOrder = 500f,
            atlasTileId = tileId,
            texturePage = 0,
        )
        val tile = AtlasTile(
            id = tileId,
            name = id,
            width = 100,
            height = 40,
            placement = io.github.psd2live.rig.model.AtlasPlacement(0, 0f, 0f, 1f, 1f, 0f),
            source = SourceLayerRef(ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW), "layer:$id", true),
        )
        val frontTileId = PuppetSourceAtlas.tileIdFor("depth:front", PuppetSourceAtlas.SOURCE_ID_RAW)
        val frontTile = AtlasTile(
            id = frontTileId,
            name = "depth:front",
            width = 100,
            height = 40,
            placement = io.github.psd2live.rig.model.AtlasPlacement(0, 0f, 40f, 1f, 1f, 0f),
            source = SourceLayerRef(ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW), "depth:front", true),
        )
        val atlas = PuppetAtlas(
            pages = listOf(AtlasPage(256, 256)),
            tiles = listOf(tile, frontTile),
        )
        val source = ArtSource(
            id = ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW),
            name = "source",
            path = null,
            format = "psd",
            layers = listOf(
                ArtSourceLayer("layer:$id", id, "", left.toInt(), top.toInt(), (right - left).toInt(), (bottom - top).toInt(), true),
                ArtSourceLayer("depth:front", "depth:front", "", left.toInt(), top.toInt(), (right - left).toInt(), (bottom - top).toInt(), true),
            ),
        )
        return PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(drawable),
            rootChildren = listOf(OrgChild.Drawable(drawableId)),
            rootPartId = null,
            canvasWidth = 400f,
            canvasHeight = 400f,
            atlas = atlas,
            sources = listOf(source),
        ).withDerivedRenderRoot()
    }

    @Test
    fun nativeSkeletonEmitsFirstClassBonesAndDqsInfluencesWithoutLimbDeformers() {
        val base = simpleQuadModel("ArmMesh", left = 100f, top = 120f, right = 220f, bottom = 150f)
        val upper = SkeletonBone(
            id = "arm_upper",
            name = "Upper Arm",
            parentId = null,
            role = BoneRole.UPPER_ARM,
            headX = 100f,
            headY = 135f,
            tailX = 160f,
            tailY = 135f,
            drawableIds = listOf("ArmMesh"),
        )
        val lower = SkeletonBone(
            id = "arm_lower",
            name = "Forearm",
            parentId = "arm_upper",
            role = BoneRole.FOREARM,
            headX = 160f,
            headY = 135f,
            tailX = 220f,
            tailY = 135f,
            drawableIds = listOf("ArmMesh"),
        )
        val spec = SkeletonSpec(
            enabled = true,
            bones = listOf(upper, lower),
            attachment = BoneAttachment.CanvasAnchor,
        )
        val skinned = SkeletonRig.applyNative(base, spec, Bounds(0f, 0f, 400f, 400f))

        // Native bones emitted, zero limb rotation deformers, zero pre-baked corrective mesh keyforms.
        assertEquals(2, skinned.bones.size)
        assertTrue(skinned.deformers.none { it is Deformer.Rotation })
        val arm = skinned.drawables.single { it.id == DrawableId("ArmMesh") }
        assertNull(arm.geometryGrid)
        assertTrue(arm.influences.isNotEmpty())
        assertTrue(arm.influences.all { it.source is InfluenceSource.Bone && it.blendMode == InfluenceBlendMode.SKIN_DQS })

        // Rest pose matches drawn positions; turning the bone moves the mesh cleanly.
        val evaluator = RigDeformationEvaluator()
        val rest = evaluator.evaluate(skinned, emptyMap()).worldPositions.getValue(DrawableId("ArmMesh"))
        val turned = evaluator.evaluate(skinned, mapOf(ParameterId(upper.parameterId) to 45f)).worldPositions.getValue(DrawableId("ArmMesh"))
        val maxDelta = rest.indices.maxOf { abs(turned[it] - rest[it]) }
        assertTrue(maxDelta > 15f, "Expected bone turn to deform mesh, maxDelta=$maxDelta")

        // Real-time SkeletonPoseSolver reads native PuppetModel.bones directly.
        val posedRest = SkeletonPoseSolver.posed(skinned, spec, emptyMap())
        val posedTurned = SkeletonPoseSolver.posed(skinned, spec, mapOf(ParameterId(upper.parameterId) to 45f))
        assertEquals(2, posedRest.size)
        assertEquals(2, posedTurned.size)
        val tipDelta = kotlin.math.hypot(
            (posedTurned[1].tailX - posedRest[1].tailX).toDouble(),
            (posedTurned[1].tailY - posedRest[1].tailY).toDouble(),
        )
        assertTrue(tipDelta > 20.0, "Expected SkeletonPoseSolver to track native bone turn, tipDelta=$tipDelta")
    }

    @Test
    fun depthSplitEmitsNativeSurfaceSliceWithZeroFollowerGlue() {
        val base = simpleQuadModel("HairMesh")
        val cmd = buildJsonObject {
            put("op", DepthSplit.OP)
            put("id", "HairFrontSlice")
            put("source", "HairMesh")
            put("layer_id", "depth:front")
            put("back_name", "Hair (back)")
            put("front_name", "Hair (front)")
            put("back_order", 490f)
            put("front_order", 510f)
            put("glue_id", "GlueDepth_Hair")
        }
        val split = RigAuthoringJournal.apply(base, cmd)

        assertTrue(split.glues.isEmpty(), "DepthSplit must not emit a one-way follower Glue")
        assertEquals(1, split.drawables.size)
        assertEquals(1, split.surfaceSlices.size)
        val slice = split.surfaceSlices.single()
        assertEquals(DrawableId("HairFrontSlice"), slice.id)
        assertEquals(DrawableId("HairMesh"), slice.meshId)
        assertEquals(510f, slice.drawOrder)

        val evaluated = RigDeformationEvaluator().evaluate(split, emptyMap()).worldPositions
        val hostPos = evaluated.getValue(DrawableId("HairMesh"))
        val slicePos = evaluated.getValue(DrawableId("HairFrontSlice"))
        assertContentEquals(hostPos, slicePos)
    }

    @Test
    fun influenceBoneAndSurfaceSliceJournalCommandsCompileAndReplay() {
        val base = simpleQuadModel("MeshA")
        val boneCmd = buildJsonObject {
            put("op", DeformInfluenceJournal.BONE_PUT)
            put("id", "Bone_Test")
            put("name", "Test Bone")
            put("rest_x", 100f)
            put("rest_y", 120f)
            put("rest_angle", 90f)
            put("length", 80f)
            put("parameter_id", "ParamBoneTest")
            put("min_angle", -45f)
            put("max_angle", 45f)
        }
        val inflCmd = DeformInfluenceJournal.encodePut(
            meshId = "MeshA",
            source = InfluenceSource.Bone(BoneId("Bone_Test")),
            weights = floatArrayOf(1f, 1f, 1f, 1f),
            blendMode = InfluenceBlendMode.SKIN_DQS,
        )
        val sliceCmd = buildJsonObject {
            put("op", DeformInfluenceJournal.SLICE_PUT)
            put("id", "SliceA")
            put("name", "Slice A")
            put("mesh_id", "MeshA")
            put("draw_order", 520f)
        }
        val (compiled, entries) = RigAuthoringJournal.compile(base, JsonArray(listOf(boneCmd, inflCmd, sliceCmd)))
        assertEquals(3, entries.size)
        assertEquals(1, compiled.bones.size)
        assertEquals(1, compiled.surfaceSlices.size)
        assertEquals(1, compiled.drawables.single().influences.size)

        val readWeights = CanvasWeightAuthoring.influenceWeights(compiled, DrawableId("MeshA"), source = InfluenceSource.Bone(BoneId("Bone_Test")))
        assertContentEquals(floatArrayOf(1f, 1f, 1f, 1f), readWeights)

        // Delete influence & bone
        val delInfl = DeformInfluenceJournal.encodeDelete("MeshA", source = InfluenceSource.Bone(BoneId("Bone_Test")))
        val delSlice = buildJsonObject { put("op", DeformInfluenceJournal.SLICE_DELETE); put("id", "SliceA") }
        val delBone = buildJsonObject { put("op", DeformInfluenceJournal.BONE_DELETE); put("id", "Bone_Test") }
        val (cleaned, _) = RigAuthoringJournal.compile(compiled, JsonArray(listOf(delInfl, delSlice, delBone)))
        assertTrue(cleaned.bones.isEmpty())
        assertTrue(cleaned.surfaceSlices.isEmpty())
        assertTrue(cleaned.drawables.single().influences.isEmpty())
    }

    @Test
    fun legacyGlueLiftsLosslesslyIntoPerMeshDeformInfluencesOnOverlayFinish() {
        val baseA = simpleQuadModel("MeshA", 100f, 100f, 150f, 150f)
        val meshB = Drawable(
            id = DrawableId("MeshB"),
            name = "MeshB",
            parentDeformerId = null,
            blendMode = BlendMode.Normal,
            maskedBy = emptyList(),
            mesh = DrawableMesh(
                positions = floatArrayOf(100f, 100f, 150f, 100f, 150f, 150f, 100f, 150f),
                uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
                indices = intArrayOf(0, 1, 2, 0, 2, 3),
            ),
            geometryGrid = null,
            drawOrder = 505f,
        )
        val twoMesh = baseA.copy(
            drawables = baseA.drawables + meshB,
            rootChildren = baseA.rootChildren + OrgChild.Drawable(DrawableId("MeshB")),
        ).withDerivedRenderRoot()

        val legacyCreateGlue = buildJsonObject {
            put("op", "canvas_create_glue")
            put("id", "GlueLegacy")
            put("mesh_a", "MeshA")
            put("mesh_b", "MeshB")
            put("distance", 10f)
        }
        val overlay = RigEditOverlay(authoringJournal = listOf(legacyCreateGlue))
        val finished = overlay.applyTo(twoMesh)

        assertTrue(finished.glues.isEmpty(), "Legacy Glue should be lifted out of PuppetModel.glues")
        val a = finished.drawables.single { it.id == DrawableId("MeshA") }
        val b = finished.drawables.single { it.id == DrawableId("MeshB") }
        assertTrue(a.influences.any { it.groupId == "GlueLegacy" && it.blendMode == InfluenceBlendMode.WEIGHTED_SUM })
        assertTrue(b.influences.any { it.groupId == "GlueLegacy" && it.blendMode == InfluenceBlendMode.WEIGHTED_SUM })
    }

    private fun twoPointDrawable(
        id: String,
        positions: FloatArray,
        parent: DeformerId? = null,
        geometryGrid: KeyformGrid<MeshDeltaForm>? = null,
        blendShapes: List<BlendShapeBinding<MeshForm>> = emptyList(),
    ): Drawable = Drawable(
        id = DrawableId(id),
        name = id,
        parentDeformerId = parent,
        blendMode = BlendMode.Normal,
        maskedBy = emptyList(),
        mesh = DrawableMesh(
            positions = positions,
            uvs = FloatArray(positions.size),
            indices = intArrayOf(0, 1, 2),
        ),
        geometryGrid = geometryGrid,
        blendShapes = blendShapes,
        drawOrder = 500f,
    )

    @Test
    fun liftAllLegacyGluesPreservesSourceBlendShapesIntoLocalShapes() {
        val paramId = ParameterId("ParamSmile")
        val param = Parameter(paramId, "Smile", min = 0f, max = 1f, default = 0f)
        val meshA = twoPointDrawable("MeshA", floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f))
        val blendForm = MeshForm(positionDeltas = floatArrayOf(20f, 40f, 0f, 0f, 0f, 0f))
        val meshB = twoPointDrawable(
            "MeshB",
            floatArrayOf(100f, 50f, 110f, 50f, 100f, 60f),
            blendShapes = listOf(
                BlendShapeBinding(
                    parameterId = paramId,
                    keys = floatArrayOf(0f, 1f),
                    neutralIndex = 0,
                    forms = listOf(null, blendForm),
                ),
            ),
        )
        val glue = Glue(
            meshA = DrawableId("MeshA"),
            meshB = DrawableId("MeshB"),
            pairs = listOf(GluePair(indexA = 0, indexB = 0, weightA = 0.5f, weightB = 0.5f)),
            intensity = 1f,
            id = "GlueBlend",
        )
        val model = PuppetModel(
            parameters = listOf(param),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(meshA, meshB),
            glues = listOf(glue),
            rootChildren = listOf(OrgChild.Drawable(meshA.id), OrgChild.Drawable(meshB.id)),
            rootPartId = null,
            canvasWidth = 400f,
            canvasHeight = 400f,
        ).withDerivedRenderRoot()

        val lifted = DeformInfluenceJournal.liftAllLegacyGlues(model)
        assertTrue(lifted.glues.isEmpty())
        val liftedA = lifted.drawables.single { it.id == DrawableId("MeshA") }
        val inflA = liftedA.influences.single()
        assertEquals(1, inflA.localShapes.size, "Source blendShapes must be sliced into DeformInfluence.localShapes")
        assertContentEquals(floatArrayOf(20f, 40f), inflA.localShapes.single().forms[1]!!.positionDeltas)

        // At ParamSmile = 1: A0 = (0, 0), B0 = (120, 90) -> welded midpoint = (60, 45), world Y negated = (60, -45).
        val eval = RigDeformationEvaluator()
        val liftedPos = eval.evaluate(lifted, mapOf(paramId to 1f)).worldPositions.getValue(DrawableId("MeshA"))
        assertEquals(60f, liftedPos[0], 1e-4f)
        assertEquals(-45f, liftedPos[1], 1e-4f)

        // Direct in-memory evaluation of unlifted PuppetModel with model.glues must match identically.
        val directPos = eval.evaluate(model, mapOf(paramId to 1f)).worldPositions.getValue(DrawableId("MeshA"))
        assertContentEquals(liftedPos, directPos)
    }

    @Test
    fun liftAllLegacyGluesExpandsChainedSeamsWithExactCrossTermsAndOrder() {
        val meshA = twoPointDrawable("MeshA", floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f))
        val meshB = twoPointDrawable("MeshB", floatArrayOf(100f, 0f, 110f, 0f, 100f, 10f))
        val meshC = twoPointDrawable("MeshC", floatArrayOf(200f, 100f, 210f, 100f, 200f, 110f))
        // Step 1: A0 <-> B0 (wA = 0.5, wB = 0.4) -> A0' = 0.5*A0 + 0.5*B0 = (50, 0), B0_1 = 0.6*B0 + 0.4*A0 = (60, 0)
        // Step 2: B0 <-> C0 (wB = 0.25, wC = 0.5) ->
        //   B0'' = 0.75*B0_1 + 0.25*C0 = 0.75*(60, 0) + 0.25*(200, 100) = (95, 25)
        //   C0'  = 0.5*C0 + 0.5*B0_1  = 0.5*(200, 100) + 0.5*(60, 0)    = (130, 50)
        val glue1 = Glue(
            meshA = DrawableId("MeshA"),
            meshB = DrawableId("MeshB"),
            pairs = listOf(GluePair(0, 0, weightA = 0.5f, weightB = 0.4f)),
            intensity = 1f,
            id = "GlueAB",
        )
        val glue2 = Glue(
            meshA = DrawableId("MeshB"),
            meshB = DrawableId("MeshC"),
            pairs = listOf(GluePair(0, 0, weightA = 0.25f, weightB = 0.5f)),
            intensity = 1f,
            id = "GlueBC",
        )
        val model = PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(meshA, meshB, meshC),
            glues = listOf(glue1, glue2),
            rootChildren = listOf(OrgChild.Drawable(meshA.id), OrgChild.Drawable(meshB.id), OrgChild.Drawable(meshC.id)),
            rootPartId = null,
            canvasWidth = 400f,
            canvasHeight = 400f,
        ).withDerivedRenderRoot()

        val lifted = DeformInfluenceJournal.liftAllLegacyGlues(model)
        assertTrue(lifted.glues.isEmpty())
        val liftedC = lifted.drawables.single { it.id == DrawableId("MeshC") }
        // C0 must receive exact cross-terms from BOTH A (order 0) and B (order 1).
        assertEquals(2, liftedC.influences.size)
        assertTrue(liftedC.influences.any { it.order == 0 && it.groupId == "GlueAB" })
        assertTrue(liftedC.influences.any { it.order == 1 && it.groupId == "GlueBC" })

        val evaluated = RigDeformationEvaluator().evaluate(lifted, emptyMap()).worldPositions
        val posA = evaluated.getValue(DrawableId("MeshA"))
        val posB = evaluated.getValue(DrawableId("MeshB"))
        val posC = evaluated.getValue(DrawableId("MeshC"))
        assertEquals(50f, posA[0], 1e-4f)
        assertEquals(0f, posA[1], 1e-4f)
        assertEquals(95f, posB[0], 1e-4f)
        assertEquals(-25f, posB[1], 1e-4f)
        assertEquals(130f, posC[0], 1e-4f)
        assertEquals(-50f, posC[1], 1e-4f)
    }

    @Test
    fun liftAllLegacyGluesHandlesSelfSeamsWithoutDroppingEitherSide() {
        val meshA = twoPointDrawable("MeshA", floatArrayOf(0f, 0f, 50f, 0f, 100f, 20f))
        // Self-seam on MeshA between v0=(0,0) and v2=(100,20):
        //   v0' = v0 + (v2 - v0) * 0.4 = (40, 8)
        //   v2' = v2 + (v0 - v2) * 0.6 = (40, 8)
        val selfGlue = Glue(
            meshA = DrawableId("MeshA"),
            meshB = DrawableId("MeshA"),
            pairs = listOf(GluePair(indexA = 0, indexB = 2, weightA = 0.4f, weightB = 0.6f)),
            intensity = 1f,
            id = "GlueSelf",
        )
        val model = PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(meshA),
            glues = listOf(selfGlue),
            rootChildren = listOf(OrgChild.Drawable(meshA.id)),
            rootPartId = null,
            canvasWidth = 400f,
            canvasHeight = 400f,
        ).withDerivedRenderRoot()

        val lifted = DeformInfluenceJournal.liftAllLegacyGlues(model)
        assertTrue(lifted.glues.isEmpty())
        val liftedA = lifted.drawables.single()
        assertTrue(liftedA.influences.isNotEmpty())
        val touchedTargets = liftedA.influences.flatMap { it.vertexIndices.toList() }.toSet()
        assertEquals(setOf(0, 2), touchedTargets, "Both v0 and v2 must be preserved on a self-seam")

        val pos = RigDeformationEvaluator().evaluate(lifted, emptyMap()).worldPositions.getValue(DrawableId("MeshA"))
        assertEquals(40f, pos[0], 1e-4f)
        assertEquals(-8f, pos[1], 1e-4f)
        assertEquals(40f, pos[4], 1e-4f)
        assertEquals(-8f, pos[5], 1e-4f)
    }

    @Test
    fun liftAllLegacyGluesDoesNotDoubleMultiplyStaticIntensityWhenDynamicTrackIsPresent() {
        val paramId = ParameterId("ParamGlue")
        val param = Parameter(paramId, "Glue", min = 0f, max = 1f, default = 0f)
        val meshA = twoPointDrawable("MeshA", floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f))
        val meshB = twoPointDrawable("MeshB", floatArrayOf(100f, 0f, 110f, 0f, 100f, 10f))
        val track = KeyformGrid<ChannelValue>(
            axes = listOf(KeyformAxis(paramId, floatArrayOf(0f, 1f))),
            cells = listOf(
                KeyformCell(intArrayOf(0), ChannelValue.Scalar(0f)),
                KeyformCell(intArrayOf(1), ChannelValue.Scalar(0.8f)),
            ),
        )
        // Static glue.intensity = 0.5f, but dynamic track overrides it: at ParamGlue=1, effective intensity is 0.8f (NOT 0.4f).
        val glue = Glue(
            meshA = DrawableId("MeshA"),
            meshB = DrawableId("MeshB"),
            pairs = listOf(GluePair(0, 0, weightA = 0.5f, weightB = 0.5f)),
            channelGrids = ChannelGrids(mapOf(FormChannel.GLUE_INTENSITY to track)),
            intensity = 0.5f,
            id = "GlueDynamic",
        )
        val model = PuppetModel(
            parameters = listOf(param),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(meshA, meshB),
            glues = listOf(glue),
            rootChildren = listOf(OrgChild.Drawable(meshA.id), OrgChild.Drawable(meshB.id)),
            rootPartId = null,
            canvasWidth = 400f,
            canvasHeight = 400f,
        ).withDerivedRenderRoot()

        val lifted = DeformInfluenceJournal.liftAllLegacyGlues(model)
        val liftedA = lifted.drawables.single { it.id == DrawableId("MeshA") }
        val inflA = liftedA.influences.single()
        assertEquals(1f, inflA.intensity, 1e-6f, "Static intensity must be 1f when dynamic intensity channel is present")
        assertEquals(1, inflA.intensityChannels.size)

        val eval = RigDeformationEvaluator()
        // At ParamGlue = 0: track = 0 -> A0 stays at 0
        val pos0 = eval.evaluate(lifted, mapOf(paramId to 0f)).worldPositions.getValue(DrawableId("MeshA"))
        assertEquals(0f, pos0[0], 1e-4f)

        // At ParamGlue = 1: track = 0.8 -> A0 = 0 + (100 - 0) * 0.5 * 0.8 = 40 (NOT 20!)
        val pos1 = eval.evaluate(lifted, mapOf(paramId to 1f)).worldPositions.getValue(DrawableId("MeshA"))
        assertEquals(40f, pos1[0], 1e-4f)
    }
}
