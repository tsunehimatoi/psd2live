package io.github.psd2live.core

import io.github.psd2live.rig.model.*
import io.github.psd2live.targets.runtime.P2lrt
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeformInfluenceJournalTest {
    private fun quadMesh(x0: Float = 0f, y0: Float = 0f, x1: Float = 100f, y1: Float = 100f) = DrawableMesh(
        positions = floatArrayOf(x0, y0, x1, y0, x1, y1, x0, y1),
        uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
        indices = intArrayOf(0, 1, 2, 0, 2, 3),
    )

    private fun simpleDrawable(
        id: String,
        parentDeformerId: DeformerId? = null,
        channelGrids: ChannelGrids = ChannelGrids.Empty,
        influences: List<DeformInfluence> = emptyList(),
    ) = Drawable(
        id = DrawableId(id),
        name = id,
        parentDeformerId = parentDeformerId,
        blendMode = BlendMode.Normal,
        maskedBy = emptyList(),
        mesh = quadMesh(),
        geometryGrid = null,
        channelGrids = channelGrids,
        influences = influences,
    )

    @Test
    fun boneDeleteReparentsChildrenToDeformerParentAndExportsCleanly() {
        val rootDef = Deformer.Rotation(
            id = DeformerId("Def_Root"),
            name = "Root",
            parent = null,
            partId = null,
            baseAngle = 0f,
            geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(0f, 0f, 0f, 1f)))),
        )
        val childWarp = Deformer.Warp(
            id = DeformerId("Def_ChildWarp"),
            name = "ChildWarp",
            parent = DeformerId("Bone_Mid"),
            partId = null,
            rows = 1,
            columns = 1,
            isQuadTransform = true,
            geometryGrid = KeyformGrid(
                emptyList(),
                listOf(KeyformCell(intArrayOf(), WarpLatticeForm(floatArrayOf(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f)))),
            ),
        )
        val childRot = Deformer.Rotation(
            id = DeformerId("Def_ChildRot"),
            name = "ChildRot",
            parent = DeformerId("Bone_Mid"),
            partId = null,
            baseAngle = 0f,
            geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(10f, 10f, 0f, 1f)))),
        )
        val deletedBone = Bone(
            id = BoneId("Bone_Mid"),
            name = "Mid",
            parent = "Def_Root",
            restX = 20f,
            restY = 20f,
            length = 40f,
        )
        val childBone = Bone(
            id = BoneId("Bone_Tip"),
            name = "Tip",
            parent = "Bone_Mid",
            restX = 40f,
            restY = 0f,
            length = 30f,
        )
        val otherBone = Bone(
            id = BoneId("Bone_Other"),
            name = "Other",
            parent = null,
            restX = 0f,
            restY = 0f,
            length = 20f,
        )
        val mesh = simpleDrawable(
            id = "MeshA",
            parentDeformerId = DeformerId("Bone_Mid"),
            influences = listOf(
                DeformInfluence(
                    source = InfluenceSource.Bone(BoneId("Bone_Mid")),
                    weights = floatArrayOf(1f, 1f, 1f, 1f),
                    blendMode = InfluenceBlendMode.SKIN_DQS,
                    id = "infl_mid",
                ),
                DeformInfluence(
                    source = InfluenceSource.Bone(BoneId("Bone_Other")),
                    weights = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f),
                    blendMode = InfluenceBlendMode.SKIN_DQS,
                    id = "infl_other",
                ),
            ),
        )
        val model = PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = listOf(rootDef, childWarp, childRot),
            drawables = listOf(mesh),
            rootChildren = listOf(OrgChild.Drawable(mesh.id)),
            rootPartId = null,
            bones = listOf(deletedBone, childBone, otherBone),
            canvasWidth = 200f,
            canvasHeight = 200f,
        )

        val updated = DeformInfluenceJournal.apply(
            model,
            buildJsonObject {
                put("op", DeformInfluenceJournal.BONE_DELETE)
                put("id", "Bone_Mid")
            },
        )

        assertFalse(updated.bones.any { it.id == BoneId("Bone_Mid") })
        assertEquals("Def_Root", updated.bones.single { it.id == BoneId("Bone_Tip") }.parent)
        assertEquals(DeformerId("Def_Root"), updated.deformers.single { it.id == DeformerId("Def_ChildWarp") }.parent)
        assertEquals(DeformerId("Def_Root"), updated.deformers.single { it.id == DeformerId("Def_ChildRot") }.parent)
        val updatedMesh = updated.drawables.single { it.id == DrawableId("MeshA") }
        assertEquals(DeformerId("Def_Root"), updatedMesh.parentDeformerId)
        assertEquals(listOf("infl_other"), updatedMesh.influences.map { it.id })

        // Evaluation and .p2lrt export must succeed with zero dangling parent IDs.
        val eval = RigDeformationEvaluator().evaluate(updated, emptyMap())
        assertEquals(8, eval.worldPositions.getValue(DrawableId("MeshA")).size)
        val p2lrt = P2lrt.write(RigIrMapper.toIr(updated))
        assertTrue(p2lrt.isNotEmpty())
    }

    @Test
    fun boneDeleteWithBoneOrNullParentClearsDeformerAndDrawableParentsWhileReparentingChildBones() {
        val boneRoot = Bone(id = BoneId("Bone_Root"), name = "Root", parent = null, restX = 0f, restY = 0f, length = 30f)
        val boneMid = Bone(id = BoneId("Bone_Mid"), name = "Mid", parent = "Bone_Root", restX = 30f, restY = 0f, length = 30f)
        val boneTip = Bone(id = BoneId("Bone_Tip"), name = "Tip", parent = "Bone_Mid", restX = 30f, restY = 0f, length = 20f)
        val childDef = Deformer.Rotation(
            id = DeformerId("Def_OnBone"),
            name = "OnBone",
            parent = DeformerId("Bone_Mid"),
            partId = null,
            baseAngle = 0f,
            geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(0f, 0f, 0f, 1f)))),
        )
        val childMesh = simpleDrawable(id = "MeshOnBone", parentDeformerId = DeformerId("Bone_Mid"))
        val model = PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = listOf(childDef),
            drawables = listOf(childMesh),
            rootChildren = listOf(OrgChild.Drawable(childMesh.id)),
            rootPartId = null,
            bones = listOf(boneRoot, boneMid, boneTip),
            canvasWidth = 200f,
            canvasHeight = 200f,
        )

        // Delete Bone_Mid (parent is Bone_Root, which is a Bone, not a Deformer).
        val afterMidDelete = DeformInfluenceJournal.apply(
            model,
            buildJsonObject {
                put("op", DeformInfluenceJournal.BONE_DELETE)
                put("id", "Bone_Mid")
            },
        )
        assertEquals("Bone_Root", afterMidDelete.bones.single { it.id == BoneId("Bone_Tip") }.parent)
        assertNull(afterMidDelete.deformers.single { it.id == DeformerId("Def_OnBone") }.parent)
        assertNull(afterMidDelete.drawables.single { it.id == DrawableId("MeshOnBone") }.parentDeformerId)
        assertTrue(P2lrt.write(RigIrMapper.toIr(afterMidDelete)).isNotEmpty())

        // Delete Bone_Root (parent is null) — Bone_Tip must become root (parent == null).
        val afterRootDelete = DeformInfluenceJournal.apply(
            afterMidDelete,
            buildJsonObject {
                put("op", DeformInfluenceJournal.BONE_DELETE)
                put("id", "Bone_Root")
            },
        )
        assertNull(afterRootDelete.bones.single { it.id == BoneId("Bone_Tip") }.parent)
        val eval = RigDeformationEvaluator().evaluate(afterRootDelete, emptyMap())
        assertEquals(8, eval.worldPositions.getValue(DrawableId("MeshOnBone")).size)
        assertTrue(P2lrt.write(RigIrMapper.toIr(afterRootDelete)).isNotEmpty())
    }

    @Test
    fun bonePutPreservesExistingBoneFlagsAndBlendShapes() {
        val blendBinding = BlendShapeBinding(
            parameterId = ParameterId("ParamBlend"),
            keys = floatArrayOf(0f, 1f),
            neutralIndex = 0,
            forms = listOf(
                RotationForm(0f, 0f, 0f, 1f, false, false),
                RotationForm(5f, -5f, 15f, 1.1f, false, false),
            ),
        )
        val existing = Bone(
            id = BoneId("Bone_Arm"),
            name = "Arm Old",
            restX = 10f,
            restY = 20f,
            restAngle = 5f,
            length = 50f,
            blendShapes = listOf(blendBinding),
            flipX = true,
            flipY = true,
            isSelectable = false,
            isVisible = false,
            isEnabled = false,
        )
        val model = PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = emptyList(),
            rootChildren = emptyList(),
            rootPartId = null,
            bones = listOf(existing),
        )

        val updated = DeformInfluenceJournal.apply(
            model,
            buildJsonObject {
                put("op", DeformInfluenceJournal.BONE_PUT)
                put("id", "Bone_Arm")
                put("name", "Arm Updated")
                put("rest_x", 30f)
                put("rest_y", 40f)
                put("rest_angle", 12f)
                put("length", 75f)
            },
        )
        val bone = updated.bones.single { it.id == BoneId("Bone_Arm") }
        assertEquals("Arm Updated", bone.name)
        assertEquals(30f, bone.restX)
        assertEquals(40f, bone.restY)
        assertEquals(12f, bone.restAngle)
        assertEquals(75f, bone.length)
        assertEquals(listOf(blendBinding), bone.blendShapes)
        assertTrue(bone.flipX)
        assertTrue(bone.flipY)
        assertFalse(bone.isSelectable)
        assertFalse(bone.isVisible)
        assertFalse(bone.isEnabled)
    }

    @Test
    fun surfaceSlicePutPreservesBlendShapesAndStripsOpacityChannelWhenExplicit() {
        val paramId = ParameterId("ParamFade")
        val drawOrderGrid = KeyformGrid<ChannelValue>(
            axes = listOf(KeyformAxis(paramId, floatArrayOf(0f, 1f))),
            cells = listOf(
                KeyformCell(intArrayOf(0), ChannelValue.Scalar(400f)),
                KeyformCell(intArrayOf(1), ChannelValue.Scalar(600f)),
            ),
        )
        val opacityGrid = KeyformGrid<ChannelValue>(
            axes = listOf(KeyformAxis(paramId, floatArrayOf(0f, 1f))),
            cells = listOf(
                KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.2f)),
                KeyformCell(intArrayOf(1), ChannelValue.Scalar(1f)),
            ),
        )
        val host = simpleDrawable(
            id = "MeshA",
            channelGrids = ChannelGrids(
                mapOf(
                    FormChannel.DRAW_ORDER to drawOrderGrid,
                    FormChannel.OPACITY to opacityGrid,
                ),
            ),
        )
        val sliceBlend = BlendShapeBinding(
            parameterId = paramId,
            keys = floatArrayOf(0f, 1f),
            neutralIndex = 0,
            forms = listOf(PartForm(500f, 1f), PartForm(520f, 0.5f)),
        )
        val priorSlice = SurfaceSlice(
            id = DrawableId("Slice_A"),
            name = "Slice A",
            meshId = host.id,
            indices = intArrayOf(0, 1, 2),
            blendShapes = listOf(sliceBlend),
        )
        val model = PuppetModel(
            parameters = listOf(Parameter(paramId, "Fade", 0f, 1f, 0f)),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(host),
            rootChildren = listOf(OrgChild.Drawable(host.id), OrgChild.Drawable(priorSlice.id)),
            rootPartId = null,
            surfaceSlices = listOf(priorSlice),
        )

        // Update WITHOUT explicit opacity: preserves blendShapes, strips DRAW_ORDER, keeps OPACITY grid.
        val withoutOpacity = DeformInfluenceJournal.apply(
            model,
            buildJsonObject {
                put("op", DeformInfluenceJournal.SLICE_PUT)
                put("id", "Slice_A")
                put("mesh_id", "MeshA")
                put("draw_order", 650f)
            },
        )
        val sliceInheritedOpacity = withoutOpacity.surfaceSlices.single { it.id == DrawableId("Slice_A") }
        assertEquals(listOf(sliceBlend), sliceInheritedOpacity.blendShapes)
        assertNull(sliceInheritedOpacity.channelGrids.gridsByChannel[FormChannel.DRAW_ORDER])
        assertNotNull(sliceInheritedOpacity.channelGrids.gridsByChannel[FormChannel.OPACITY])

        // Update WITH explicit opacity: preserves blendShapes and strips BOTH DRAW_ORDER and OPACITY grids.
        val withExplicitOpacity = DeformInfluenceJournal.apply(
            withoutOpacity,
            buildJsonObject {
                put("op", DeformInfluenceJournal.SLICE_PUT)
                put("id", "Slice_A")
                put("mesh_id", "MeshA")
                put("draw_order", 650f)
                put("opacity", 0.4f)
            },
        )
        val sliceExplicitOpacity = withExplicitOpacity.surfaceSlices.single { it.id == DrawableId("Slice_A") }
        assertEquals(0.4f, sliceExplicitOpacity.opacity, 1e-5f)
        assertEquals(listOf(sliceBlend), sliceExplicitOpacity.blendShapes)
        assertNull(sliceExplicitOpacity.channelGrids.gridsByChannel[FormChannel.DRAW_ORDER])
        assertNull(sliceExplicitOpacity.channelGrids.gridsByChannel[FormChannel.OPACITY])
    }

    @Test
    fun influencePutRemapsSourceRestOffsetsAndShapesAcrossDenseAndSparseLayouts() {
        val paramId = ParameterId("ParamMod")
        val shapeParam = ParameterId("ParamShape")
        // Dense influence across 4 vertices:
        // mesh.positions = [0, 0, 100, 0, 100, 100, 0, 100]
        val denseRest = floatArrayOf(10f, 11f, 20f, 21f, 30f, 31f, 40f, 41f)
        val denseOffsets = KeyformGrid(
            axes = listOf(KeyformAxis(paramId, floatArrayOf(0f, 1f))),
            cells = listOf(
                KeyformCell(intArrayOf(0), MeshDeltaForm(FloatArray(8))),
                KeyformCell(intArrayOf(1), MeshDeltaForm(floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f))),
            ),
        )
        val denseShapes = listOf(
            BlendShapeBinding(
                parameterId = shapeParam,
                keys = floatArrayOf(0f, 1f),
                neutralIndex = 0,
                forms = listOf(
                    MeshForm(FloatArray(8)),
                    MeshForm(floatArrayOf(10f, 20f, 30f, 40f, 50f, 60f, 70f, 80f)),
                ),
            ),
        )
        val denseInfl = DeformInfluence(
            source = InfluenceSource.DeformerChain(null),
            weights = floatArrayOf(1f, 1f, 1f, 1f),
            blendMode = InfluenceBlendMode.WEIGHTED_SUM,
            vertexIndices = IntArray(0),
            sourceRestPositions = denseRest,
            localOffsets = denseOffsets,
            localShapes = denseShapes,
            id = "infl_chain",
        )
        val mesh = simpleDrawable(id = "MeshA", influences = listOf(denseInfl))
        val model = PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(mesh),
            rootChildren = listOf(OrgChild.Drawable(mesh.id)),
            rootPartId = null,
        )

        // 1. Dense -> Sparse [3, 1]
        val afterDenseToSparse = DeformInfluenceJournal.apply(
            model,
            buildJsonObject {
                put("op", DeformInfluenceJournal.OP_PUT)
                put("mesh_id", "MeshA")
                put("id", "infl_chain")
                put("source_kind", "deformer_chain")
                put("weights", buildJsonArray { add(0.8f); add(0.6f) })
                put("vertex_indices", buildJsonArray { add(3); add(1) })
            },
        )
        val sparse1 = afterDenseToSparse.drawables.single().influences.single()
        assertContentEquals(intArrayOf(3, 1), sparse1.vertexIndices)
        assertContentEquals(floatArrayOf(40f, 41f, 20f, 21f), assertNotNull(sparse1.sourceRestPositions))
        assertContentEquals(floatArrayOf(7f, 8f, 3f, 4f), assertNotNull(sparse1.localOffsets).cells[1].form.positionDeltas)
        assertContentEquals(floatArrayOf(70f, 80f, 30f, 40f), sparse1.localShapes.single().forms[1]!!.positionDeltas)

        // 2. Sparse [3, 1] -> Different Sparse [1, 2, 3]
        // Vertex 1 & 3 keep their values; newly added vertex 2 gets mesh.positions[2]=(100f, 100f) and 0f deltas!
        val afterSparseToSparse = DeformInfluenceJournal.apply(
            afterDenseToSparse,
            buildJsonObject {
                put("op", DeformInfluenceJournal.OP_PUT)
                put("mesh_id", "MeshA")
                put("id", "infl_chain")
                put("source_kind", "deformer_chain")
                put("weights", buildJsonArray { add(0.6f); add(0.5f); add(0.8f) })
                put("vertex_indices", buildJsonArray { add(1); add(2); add(3) })
            },
        )
        val sparse2 = afterSparseToSparse.drawables.single().influences.single()
        assertContentEquals(intArrayOf(1, 2, 3), sparse2.vertexIndices)
        assertContentEquals(floatArrayOf(20f, 21f, 100f, 100f, 40f, 41f), assertNotNull(sparse2.sourceRestPositions))
        assertContentEquals(floatArrayOf(3f, 4f, 0f, 0f, 7f, 8f), assertNotNull(sparse2.localOffsets).cells[1].form.positionDeltas)
        assertContentEquals(floatArrayOf(30f, 40f, 0f, 0f, 70f, 80f), sparse2.localShapes.single().forms[1]!!.positionDeltas)

        // 3. Sparse [1, 2, 3] -> Dense (vertex 0 unmapped -> mesh.positions[0]=(0f, 0f) and 0f deltas)
        val afterSparseToDense = DeformInfluenceJournal.apply(
            afterSparseToSparse,
            buildJsonObject {
                put("op", DeformInfluenceJournal.OP_PUT)
                put("mesh_id", "MeshA")
                put("id", "infl_chain")
                put("source_kind", "deformer_chain")
                put("weights", buildJsonArray { add(0.1f); add(0.6f); add(0.5f); add(0.8f) })
            },
        )
        val dense2 = afterSparseToDense.drawables.single().influences.single()
        assertEquals(0, dense2.vertexIndices.size)
        assertContentEquals(floatArrayOf(0f, 0f, 20f, 21f, 100f, 100f, 40f, 41f), assertNotNull(dense2.sourceRestPositions))
        assertContentEquals(floatArrayOf(0f, 0f, 3f, 4f, 0f, 0f, 7f, 8f), assertNotNull(dense2.localOffsets).cells[1].form.positionDeltas)
        assertContentEquals(floatArrayOf(0f, 0f, 30f, 40f, 0f, 0f, 70f, 80f), dense2.localShapes.single().forms[1]!!.positionDeltas)
    }

    @Test
    fun bonePutMapsExistingParameterRangeAndPreservesOmittedGridAndPart() {
        val param = Parameter(
            id = ParameterId("ParamArm"),
            name = "Arm",
            min = 0f,
            max = 1f,
            default = 0.25f,
        )
        val model = PuppetModel(
            parameters = listOf(param),
            parts = listOf(Part(PartId("PartArm"), "Arm", emptyList())),
            deformers = emptyList(),
            drawables = emptyList(),
            rootChildren = emptyList(),
            rootPartId = null,
        )

        val created = DeformInfluenceJournal.apply(
            model,
            buildJsonObject {
                put("op", DeformInfluenceJournal.BONE_PUT)
                put("id", "Bone_Arm")
                put("name", "Arm")
                put("part_id", "PartArm")
                put("rest_x", 10f)
                put("rest_y", 20f)
                put("rest_angle", 0f)
                put("length", 40f)
                put("parameter_id", "ParamArm")
                put("min_angle", -30f)
                put("max_angle", 60f)
            },
        )
        val bone = created.bones.single()
        val grid = assertNotNull(bone.geometryGrid)
        assertContentEquals(floatArrayOf(0f, 0.25f, 1f), grid.axes.single().keys)
        assertEquals(-30f, grid.cells[0].form.angle, 1e-4f)
        assertEquals(0f, grid.cells[1].form.angle, 1e-4f)
        assertEquals(60f, grid.cells[2].form.angle, 1e-4f)
        assertEquals(PartId("PartArm"), bone.partId)

        // Updating without parameter_id / part_id preserves prior grid & partId.
        val updated = DeformInfluenceJournal.apply(
            created,
            buildJsonObject {
                put("op", DeformInfluenceJournal.BONE_PUT)
                put("id", "Bone_Arm")
                put("name", "Arm Renamed")
                put("rest_x", 10f)
                put("rest_y", 20f)
                put("rest_angle", 0f)
                put("length", 45f)
            },
        )
        val updatedBone = updated.bones.single()
        assertEquals("Arm Renamed", updatedBone.name)
        assertEquals(PartId("PartArm"), updatedBone.partId)
        assertEquals(grid, updatedBone.geometryGrid)
    }
}
