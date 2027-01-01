/**
 * Verifies native skeleton bones, DQS skinning, depth-split surface slices,
 * pose evaluation, rebased blend shapes, bone colliders, and cross-space welds.
 */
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
    fun depthSplitPromotesFollowerGlueToNativeSurfaceSlice() {
        val base = simpleQuadModel("HairMesh")
        val host = base.drawables.single()
        val front = host.copy(
            id = DrawableId("HairFrontSlice"),
            name = "Hair (front)",
            drawOrder = 510f,
            atlasTileId = PuppetSourceAtlas.tileIdFor("depth:front", PuppetSourceAtlas.SOURCE_ID_RAW),
        )
        val followerGlue = Glue(
            meshA = host.id,
            meshB = front.id,
            pairs = (0 until 4).map { GluePair(it, it, 0f, 1f) },
            intensity = 1f,
            id = "GlueDepth_Hair",
        )
        val withGlue = base.copy(
            drawables = listOf(host, front),
            rootChildren = listOf(OrgChild.Drawable(host.id), OrgChild.Drawable(front.id)),
            glues = listOf(followerGlue),
        ).withDerivedRenderRoot()
        val split = DepthSplit.promoteFollowerGlueToSurfaceSlice(withGlue, "GlueDepth_Hair")

        assertTrue(split.glues.isEmpty(), "DepthSplit promotion must remove the follower Glue")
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
    fun nativeSkeletonPosesUseNeutralFormAtZeroWithoutMinAngleBias() {
        val base = simpleQuadModel("TailMesh", left = 160f, top = 180f, right = 260f, bottom = 220f)
        val tail = SkeletonBone(
            id = "tail_0",
            name = "Tail",
            parentId = null,
            role = BoneRole.TAIL,
            headX = 160f,
            headY = 200f,
            tailX = 260f,
            tailY = 200f,
            minAngle = -45f,
            maxAngle = 45f,
            drawableIds = listOf("TailMesh"),
        )
        val spec = SkeletonSpec(
            enabled = true,
            bones = listOf(tail),
            attachment = BoneAttachment.CanvasAnchor,
            rigPoses = true,
        )
        val skinned = SkeletonRig.applyNative(base, spec, Bounds(0f, 0f, 400f, 400f))
        val nativeBone = skinned.bones.single { it.id == BoneId(tail.deformerId) }
        val pose = SkeletonPoses.tailSwing
        val binding = nativeBone.blendShapes.single { it.parameterId == pose.id }

        val expectedTurn = SkeletonPoses.turnsAt(spec, pose, 1f).getValue(tail.id)
        val positiveKeyIndex = binding.keys.indexOfFirst { it == 1f }
        assertTrue(positiveKeyIndex >= 0)
        val positiveForm = assertNotNull(binding.forms[positiveKeyIndex])
        // Neutral form at 0f has angle 0f, NOT minAngle (-45f).
        assertEquals(expectedTurn * tail.direction, positiveForm.angle, 1e-4f)

        val eval = RigDeformationEvaluator()
        val viaPose = eval.evaluate(skinned, mapOf(pose.id to 1f)).worldPositions.getValue(DrawableId("TailMesh"))
        val viaBoneParam = eval.evaluate(skinned, mapOf(ParameterId(tail.parameterId) to expectedTurn)).worldPositions.getValue(DrawableId("TailMesh"))
        for (i in viaPose.indices) {
            assertEquals(viaBoneParam[i], viaPose[i], 1e-3f, "Pose evaluation mismatch at index $i")
        }
    }

    @Test
    fun nativeSkeletonRebasesParentedBlendShapesIntoCanvasSpace() {
        val warpId = DeformerId("WarpArm")
        val paramBlend = ParameterId("ParamArmFlex")
        val drawableId = DrawableId("ArmMesh")
        // Warp maps normalized 0..1 to [100..300, 100..300] in canvas space (200x200).
        val warp = Deformer.Warp(
            id = warpId,
            name = "Arm Warp",
            parent = null,
            partId = null,
            columns = 1,
            rows = 1,
            isQuadTransform = false,
            geometryGrid = KeyformGrid(
                axes = emptyList(),
                cells = listOf(
                    KeyformCell(
                        intArrayOf(),
                        WarpLatticeForm(floatArrayOf(100f, 100f, 300f, 100f, 100f, 300f, 300f, 300f)),
                    ),
                ),
            ),
        )
        // Local 0..1 quad covering [0.0..0.5, 0.25..0.5] -> canvas [100..200, 150..200].
        val localPositions = floatArrayOf(0f, 0.25f, 0.5f, 0.25f, 0.5f, 0.5f, 0f, 0.5f)
        // Blend shape shifts every vertex by (+0.1, +0.2) in warp space -> (+20, +40) in canvas space.
        val localDeltas = floatArrayOf(0.1f, 0.2f, 0.1f, 0.2f, 0.1f, 0.2f, 0.1f, 0.2f)
        val drawable = Drawable(
            id = drawableId,
            name = "ArmMesh",
            parentDeformerId = warpId,
            blendMode = BlendMode.Normal,
            maskedBy = emptyList(),
            mesh = DrawableMesh(
                positions = localPositions,
                uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
                indices = intArrayOf(0, 1, 2, 0, 2, 3),
            ),
            geometryGrid = null,
            blendShapes = listOf(
                BlendShapeBinding(
                    parameterId = paramBlend,
                    keys = floatArrayOf(0f, 1f),
                    neutralIndex = 0,
                    forms = listOf(null, MeshForm(positionDeltas = localDeltas)),
                ),
            ),
            drawOrder = 500f,
        )
        val base = PuppetModel(
            parameters = listOf(Parameter(paramBlend, "Arm Flex", 0f, 1f, 0f, kind = ParameterKind.BLEND_SHAPE)),
            parts = emptyList(),
            deformers = listOf(warp),
            drawables = listOf(drawable),
            rootChildren = listOf(OrgChild.Drawable(drawableId)),
            rootPartId = null,
            canvasWidth = 400f,
            canvasHeight = 400f,
        ).withDerivedRenderRoot()

        val upper = SkeletonBone(
            id = "arm_upper",
            name = "Upper Arm",
            parentId = null,
            role = BoneRole.UPPER_ARM,
            headX = 100f,
            headY = 175f,
            tailX = 200f,
            tailY = 175f,
            drawableIds = listOf("ArmMesh"),
        )
        val spec = SkeletonSpec(
            enabled = true,
            bones = listOf(upper),
            attachment = BoneAttachment.CanvasAnchor,
        )
        val skinned = SkeletonRig.applyNative(base, spec, Bounds(0f, 0f, 400f, 400f), lockedTopology = setOf("ArmMesh"))
        val skinnedArm = skinned.drawables.single { it.id == drawableId }
        assertNull(skinnedArm.parentDeformerId)

        val eval = RigDeformationEvaluator()
        val expected = eval.evaluate(base, mapOf(paramBlend to 1f)).worldPositions.getValue(drawableId)
        val actual = eval.evaluate(skinned, mapOf(paramBlend to 1f)).worldPositions.getValue(drawableId)
        for (i in expected.indices) {
            assertEquals(expected[i], actual[i], 1e-3f, "Rebased blendShape mismatch at component $i")
        }
    }

    @Test
    fun rigIrCompilerPreservesStandaloneCollidersAttachedToNativeBones() {
        val base = simpleQuadModel("ArmMesh")
        val boneId = BoneId("Bone_NativeArm")
        val puppet = base.copy(
            bones = listOf(Bone(id = boneId, name = "Native Arm", restX = 120f, restY = 120f, length = 60f)),
        )
        val image = java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val atlas = PackedAtlas(
            pages = listOf(AtlasPage(image, ByteArray(0))),
            placementByLayerId = emptyMap(),
        )
        val bounds = Bounds(0f, 0f, 400f, 400f)
        val analysis = PipelineAnalysis(
            source = WorkspaceSourceArt(400, 400, emptyList(), emptyList()),
            layers = emptyList(),
            anchors = RigAnchors(bounds, bounds, bounds, 200f, 200f, 200f, 220f, 250f, 320f),
            warnings = emptyList(),
            preview = image,
        )
        val rig = BuiltRig(
            puppet = puppet,
            pageByDrawableId = mapOf("ArmMesh" to 0),
            sourceBoundsByDrawableId = emptyMap(),
            layerIdByDrawableId = emptyMap(),
            faceCenterX = 200f,
            faceCenterY = 200f,
            faceRadiusX = 50f,
            faceRadiusY = 50f,
            warnings = emptyList(),
        )
        val config = PipelineConfig(
            rigEdits = RigEditOverlay(
                colliders = listOf(
                    RigCollider(id = "col_bone", deformerId = boneId.raw, radiusA = 14f),
                    RigCollider(id = "col_unknown", deformerId = "Deformer_Missing", radiusA = 14f),
                ),
            ),
        )
        val ir = RigIrCompiler.compile(analysis, atlas, rig, config)
        assertEquals(listOf("col_bone"), ir.advanced.colliders.map { it.id })
        assertEquals(boneId.raw, ir.advanced.colliders.single().deformer)
    }

    @Test
    fun weldGroupsOfModelMatchesCrossSpaceVerticesInWorldSpace() {
        val warpAId = DeformerId("WarpA")
        val warpCId = DeformerId("WarpC")
        // WarpA maps 0..1 -> [100..200, 100..200]; local (0.5, 0.5) -> canvas (150, 150).
        val warpA = Deformer.Warp(
            id = warpAId, name = "WarpA", parent = null, partId = null, columns = 1, rows = 1, isQuadTransform = false,
            geometryGrid = KeyformGrid(
                emptyList(),
                listOf(KeyformCell(intArrayOf(), WarpLatticeForm(floatArrayOf(100f, 100f, 200f, 100f, 100f, 200f, 200f, 200f)))),
            ),
        )
        // WarpC maps 0..1 -> [300..400, 300..400]; local (0.5, 0.5) -> canvas (350, 350).
        val warpC = Deformer.Warp(
            id = warpCId, name = "WarpC", parent = null, partId = null, columns = 1, rows = 1, isQuadTransform = false,
            geometryGrid = KeyformGrid(
                emptyList(),
                listOf(KeyformCell(intArrayOf(), WarpLatticeForm(floatArrayOf(300f, 300f, 400f, 300f, 300f, 400f, 400f, 400f)))),
            ),
        )
        val groupInfl = DeformInfluence(
            source = InfluenceSource.DeformerChain(null),
            weights = floatArrayOf(1f),
            vertexIndices = intArrayOf(0),
            blendMode = InfluenceBlendMode.WEIGHTED_SUM,
            groupId = "CrossSpaceSeam",
        )
        val meshA = twoPointDrawable("WarpMeshA", floatArrayOf(0.5f, 0.5f, 0.6f, 0.5f, 0.5f, 0.6f), parent = warpAId)
            .copy(influences = listOf(groupInfl))
        val meshB = twoPointDrawable("RootMeshB", floatArrayOf(150f, 150f, 160f, 150f, 150f, 160f), parent = null)
            .copy(influences = listOf(groupInfl))
        val meshC = twoPointDrawable("WarpMeshC", floatArrayOf(0.5f, 0.5f, 0.6f, 0.5f, 0.5f, 0.6f), parent = warpCId)
            .copy(influences = listOf(groupInfl))

        val model = PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = listOf(warpA, warpC),
            drawables = listOf(meshA, meshB, meshC),
            rootChildren = listOf(OrgChild.Drawable(meshA.id), OrgChild.Drawable(meshB.id), OrgChild.Drawable(meshC.id)),
            rootPartId = null,
            canvasWidth = 500f,
            canvasHeight = 500f,
        ).withDerivedRenderRoot()

        val welds = WeldGroups.ofModel(model)
        val vA = MeshVertex("WarpMeshA", 0)
        val vB = MeshVertex("RootMeshB", 0)
        val vC = MeshVertex("WarpMeshC", 0)

        assertTrue(welds.isWelded(vA), "WarpMeshA:0 should weld with coincident RootMeshB:0 in world space")
        assertTrue(welds.isWelded(vB), "RootMeshB:0 should weld with coincident WarpMeshA:0 in world space")
        assertEquals(listOf(vB, vA), welds.members(vA))
        assertFalse(welds.isWelded(vC), "WarpMeshC:0 shares only local (0.5, 0.5) coords, 283px away in world space, so it must NOT weld")
    }
}
