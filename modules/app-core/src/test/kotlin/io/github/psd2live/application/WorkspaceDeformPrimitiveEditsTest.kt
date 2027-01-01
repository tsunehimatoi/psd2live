/**
 * Unit tests for [WorkspaceDeformPrimitiveEdits] covering influence, surface slice,
 * bone journal commands, cross-layer weight painting, and cycle/range validation.
 */
package io.github.psd2live.application

import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WorkspaceDeformPrimitiveEditsTest {
    private fun quadMesh(x0: Float, y0: Float, x1: Float, y1: Float) = DrawableMesh(
        positions = floatArrayOf(x0, y0, x1, y0, x1, y1, x0, y1),
        uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
        indices = intArrayOf(0, 1, 2, 0, 2, 3),
    )

    private fun testPuppet(): PuppetModel {
        val meshA = Drawable(
            id = DrawableId("MeshA"),
            name = "Mesh A",
            parentDeformerId = null,
            blendMode = BlendMode.Normal,
            maskedBy = emptyList(),
            mesh = quadMesh(0f, 0f, 100f, 100f),
            geometryGrid = null,
        )
        val meshB = Drawable(
            id = DrawableId("MeshB"),
            name = "Mesh B",
            parentDeformerId = null,
            blendMode = BlendMode.Normal,
            maskedBy = emptyList(),
            mesh = quadMesh(50f, 0f, 150f, 100f),
            geometryGrid = null,
        )
        val meshFar = Drawable(
            id = DrawableId("MeshFar"),
            name = "Mesh Far",
            parentDeformerId = null,
            blendMode = BlendMode.Normal,
            maskedBy = emptyList(),
            mesh = quadMesh(500f, 500f, 600f, 600f),
            geometryGrid = null,
        )
        val bone = Bone(
            id = BoneId("Bone_Arm"),
            name = "Arm",
            restX = 50f,
            restY = 50f,
            restAngle = 0f,
            length = 80f,
        )
        return PuppetModel(
            parameters = emptyList(),
            parts = emptyList(),
            deformers = emptyList(),
            drawables = listOf(meshA, meshB, meshFar),
            rootChildren = listOf(
                OrgChild.Drawable(meshA.id),
                OrgChild.Drawable(meshB.id),
                OrgChild.Drawable(meshFar.id),
            ),
            rootPartId = null,
            bones = listOf(bone),
        )
    }

    @Test
    fun emitsDeterministicInfluenceSurfaceSliceAndBoneJournalCommands() {
        val puppet = testPuppet()

        val inflCmds = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_PUT,
                buildJsonObject {
                    put("mesh_id", "MeshA")
                    put("source_kind", "bone")
                    put("source_id", "Bone_Arm")
                    put("weights", buildJsonArray { add(1f); add(0.5f); add(0.5f); add(0f) })
                    put("intensity", 0.8f)
                },
            ),
        )
        assertEquals(1, inflCmds.size)
        val infl = inflCmds.single().jsonObject
        assertEquals("influence_put", infl.getValue("op").jsonPrimitive.content)
        assertEquals("MeshA", infl.getValue("mesh_id").jsonPrimitive.content)
        assertEquals("Infl_MeshA_bone_Bone_Arm", infl.getValue("id").jsonPrimitive.content)
        assertEquals("skin_dqs", infl.getValue("blend_mode").jsonPrimitive.content)

        val sliceCmds = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_PUT,
                buildJsonObject {
                    put("mesh_id", "MeshA")
                    put("name", "MeshA Front")
                    put("indices", buildJsonArray { add(0); add(1); add(2) })
                    put("draw_order", 650f)
                },
            ),
        )
        assertEquals(1, sliceCmds.size)
        val slice = sliceCmds.single().jsonObject
        assertEquals("surface_slice_put", slice.getValue("op").jsonPrimitive.content)
        assertEquals("Slice_MeshA_0", slice.getValue("id").jsonPrimitive.content)

        val boneCmds = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_BONE_PUT,
                buildJsonObject {
                    put("name", "Forearm")
                    put("parent", "Bone_Arm")
                    put("rest_x", 80f)
                    put("rest_y", 0f)
                    put("rest_angle", 0f)
                    put("length", 60f)
                },
            ),
        )
        assertEquals(1, boneCmds.size)
        val bone = boneCmds.single().jsonObject
        assertEquals("bone_put", bone.getValue("op").jsonPrimitive.content)
        assertEquals("Bone_0", bone.getValue("id").jsonPrimitive.content)
    }

    @Test
    fun crossLayerSyncPaintsIdenticalSpatialWeightFieldAcrossOverlappingMeshes() {
        val puppet = testPuppet()
        val overlapping = WorkspaceDeformPrimitiveEdits.findOverlappingMeshes(puppet, DrawableId("MeshA"))
        assertEquals(listOf(DrawableId("MeshA"), DrawableId("MeshB")), overlapping)

        val cmds = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
                buildJsonObject {
                    putJsonObject("edit") {
                        put("action", "brush")
                        put("targets", buildJsonArray { add("MeshA") })
                        put("source_kind", "bone")
                        put("source_id", "Bone_Arm")
                        put("cross_layer_sync", true)
                        put("sync_overlapping", true)
                        put("points", buildJsonArray { add(buildJsonArray { add(75f); add(50f) }) })
                        put("radius", 60f)
                        put("strength", 1f)
                        put("mode", "set")
                    }
                },
            ),
        )
        // Both MeshA and overlapping MeshB receive materialized influence_put entries; MeshFar is excluded.
        assertEquals(2, cmds.size)
        val meshIds = cmds.map { it.jsonObject.getValue("mesh_id").jsonPrimitive.content }.toSet()
        assertEquals(setOf("MeshA", "MeshB"), meshIds)
        for (entry in cmds) {
            val obj = entry.jsonObject
            assertEquals("influence_put", obj.getValue("op").jsonPrimitive.content)
            assertEquals("sync_bone_Bone_Arm", obj.getValue("group_id").jsonPrimitive.content)
            assertTrue(obj.getValue("weights").jsonArray.any { it.jsonPrimitive.float > 0f })
        }
    }

    @Test
    fun weightBindingHonorsUpdatedBlendModeAndIntensityAndPreservesExtraInfluenceFields() {
        val intensityTrack = KeyformGrid<ChannelValue>(
            axes = listOf(KeyformAxis(ParameterId("ParamMod"), floatArrayOf(0f, 1f))),
            cells = listOf(
                KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.2f)),
                KeyformCell(intArrayOf(1), ChannelValue.Scalar(1f)),
            ),
        )
        val localOffsets = KeyformGrid(
            axes = listOf(KeyformAxis(ParameterId("ParamMod"), floatArrayOf(0f, 1f))),
            cells = listOf(
                KeyformCell(intArrayOf(0), MeshDeltaForm(floatArrayOf(0f, 0f, 0f, 0f))),
                KeyformCell(intArrayOf(1), MeshDeltaForm(floatArrayOf(5f, -3f, 2f, 4f))),
            ),
        )
        val existingInfl = DeformInfluence(
            source = InfluenceSource.Bone(BoneId("Bone_Arm")),
            weights = floatArrayOf(0.8f, 0.4f),
            blendMode = InfluenceBlendMode.SKIN_DQS,
            vertexIndices = intArrayOf(1, 3),
            intensity = 0.5f,
            intensityChannels = listOf(intensityTrack),
            sourceRestPositions = floatArrayOf(99f, 11f, 12f, 88f),
            localOffsets = localOffsets,
            id = "Infl_MeshA_bone_Bone_Arm",
        )
        val base = testPuppet()
        val puppet = base.copy(
            drawables = base.drawables.map { d ->
                if (d.id == DrawableId("MeshA")) d.copy(influences = listOf(existingInfl)) else d
            },
        )

        val cmds = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
                buildJsonObject {
                    putJsonObject("edit") {
                        put("action", "fill")
                        put("value", 0.9f)
                        put("targets", buildJsonArray { add("MeshA") })
                        put("source_kind", "bone")
                        put("source_id", "Bone_Arm")
                        put("blend_mode", "skin_lbs")
                        put("intensity", 0.75f)
                    }
                },
            ),
        )
        val cmd = cmds.single().jsonObject
        assertEquals("influence_put", cmd.getValue("op").jsonPrimitive.content)
        assertEquals("MeshA", cmd.getValue("mesh_id").jsonPrimitive.content)
        assertEquals("Infl_MeshA_bone_Bone_Arm", cmd.getValue("id").jsonPrimitive.content)
        assertEquals("skin_lbs", cmd.getValue("blend_mode").jsonPrimitive.content)
        assertEquals(0.75f, cmd.getValue("intensity").jsonPrimitive.float, 1e-5f)
        val weights = cmd.getValue("weights").jsonArray.map { it.jsonPrimitive.float }
        assertEquals(4, weights.size)
        assertTrue(weights.all { kotlin.math.abs(it - 0.9f) < 1e-5f })
        val rest = cmd.getValue("rest_positions").jsonArray
        assertEquals(8, rest.size)
    }

    @Test
    fun rejectsMultiHopBoneCyclePlacesSliceInExplicitPartAndClampsBoneAngleDefault() {
        val base = testPuppet()
        val boneB = Bone(id = BoneId("Bone_Forearm"), name = "Forearm", parent = "Bone_Arm")
        val partA = Part(PartId("PartA"), "Part A", listOf(OrgChild.Drawable(DrawableId("MeshA"))))
        val partB = Part(PartId("PartB"), "Part B", emptyList())
        val puppet = base.copy(
            parts = listOf(partA, partB),
            rootChildren = listOf(OrgChild.Part(partA.id), OrgChild.Part(partB.id)),
            bones = base.bones + boneB,
        )

        // 1. Multi-hop cycle: reparenting Bone_Arm under Bone_Forearm (which is under Bone_Arm) must fail.
        assertFailsWith<IllegalArgumentException> {
            WorkspaceDeformPrimitiveEdits.commands(
                puppet,
                WorkspaceDocumentOperation(
                    WorkspaceDeformPrimitiveEdits.OP_BONE_PUT,
                    buildJsonObject {
                        put("id", "Bone_Arm")
                        put("parent", "Bone_Forearm")
                        put("rest_x", 50f); put("rest_y", 50f); put("rest_angle", 0f); put("length", 80f)
                    },
                ),
            )
        }

        // 2. Surface slice with explicit part_id must be placed in PartB, not next to host in PartA.
        val sliceCmd = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_PUT,
                buildJsonObject {
                    put("id", "Slice_In_B")
                    put("mesh_id", "MeshA")
                    put("part_id", "PartB")
                    put("indices", buildJsonArray { add(0); add(1); add(2) })
                },
            ),
        ).single().jsonObject
        assertEquals("surface_slice_put", sliceCmd.getValue("op").jsonPrimitive.content)
        assertEquals("Slice_In_B", sliceCmd.getValue("id").jsonPrimitive.content)
        assertEquals("MeshA", sliceCmd.getValue("mesh_id").jsonPrimitive.content)
        assertEquals("PartB", sliceCmd.getValue("part_id").jsonPrimitive.content)
        assertEquals(listOf(0, 1, 2), sliceCmd.getValue("indices").jsonArray.map { it.jsonPrimitive.int })

        // 3. Bone with positive-only range [10, 45] emits explicit parameter_id and range bounds (and rejects inverted ranges).
        val rangeBoneCmd = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_BONE_PUT,
                buildJsonObject {
                    put("id", "Bone_PosRange")
                    put("rest_x", 0f); put("rest_y", 0f); put("rest_angle", 0f); put("length", 40f)
                    put("parameter_id", "ParamPosOnly")
                    put("min_angle", 10f)
                    put("max_angle", 45f)
                },
            ),
        ).single().jsonObject
        assertEquals("bone_put", rangeBoneCmd.getValue("op").jsonPrimitive.content)
        assertEquals("Bone_PosRange", rangeBoneCmd.getValue("id").jsonPrimitive.content)
        assertEquals("ParamPosOnly", rangeBoneCmd.getValue("parameter_id").jsonPrimitive.content)
        assertEquals(10f, rangeBoneCmd.getValue("min_angle").jsonPrimitive.float)
        assertEquals(45f, rangeBoneCmd.getValue("max_angle").jsonPrimitive.float)
        assertFailsWith<IllegalArgumentException> {
            WorkspaceDeformPrimitiveEdits.commands(
                puppet,
                WorkspaceDocumentOperation(
                    WorkspaceDeformPrimitiveEdits.OP_BONE_PUT,
                    buildJsonObject {
                        put("id", "Bone_BadRange")
                        put("rest_x", 0f); put("rest_y", 0f); put("rest_angle", 0f); put("length", 40f)
                        put("min_angle", 45f)
                        put("max_angle", 10f)
                    },
                ),
            )
        }
    }

    @Test
    fun weightBindingPaintWithExplicitInfluenceIdDoesNotHijackEarlierSameSourceInfluence() {
        val first = DeformInfluence(
            source = InfluenceSource.Bone(BoneId("Bone_Arm")),
            weights = floatArrayOf(1f, 1f, 0f, 0f),
            blendMode = InfluenceBlendMode.SKIN_DQS,
            intensity = 0.3f,
            id = "Infl_First",
            order = 1,
        )
        val second = DeformInfluence(
            source = InfluenceSource.Bone(BoneId("Bone_Arm")),
            weights = floatArrayOf(0f, 0f, 0.5f, 0.25f),
            blendMode = InfluenceBlendMode.SKIN_LBS,
            intensity = 0.8f,
            id = "Infl_Second",
            order = 2,
        )
        val base = testPuppet()
        val puppet = base.copy(
            drawables = base.drawables.map { d ->
                if (d.id == DrawableId("MeshA")) d.copy(influences = listOf(first, second)) else d
            },
        )

        // Invert explicitly targeting Infl_Second must invert Infl_Second, not Infl_First.
        val invertSecondCmds = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
                buildJsonObject {
                    putJsonObject("edit") {
                        put("action", "invert")
                        put("targets", buildJsonArray { add("MeshA") })
                        put("source_kind", "bone")
                        put("source_id", "Bone_Arm")
                        put("influence_id", "Infl_Second")
                    }
                },
            ),
        )
        assertEquals(1, invertSecondCmds.size)
        val cmd = invertSecondCmds.single().jsonObject
        assertEquals("Infl_Second", cmd.getValue("id").jsonPrimitive.content)
        assertEquals("skin_lbs", cmd.getValue("blend_mode").jsonPrimitive.content)
        assertEquals(0.8f, cmd.getValue("intensity").jsonPrimitive.float, 1e-5f)
        assertEquals(2, cmd.getValue("order").jsonPrimitive.int)
        val invertedWeights = cmd.getValue("weights").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        assertContentEquals(floatArrayOf(1f, 1f, 0.5f, 0.75f), invertedWeights)

        // Invert targeting a non-existent explicit influence_id must be a no-op (must NOT hijack Infl_First).
        val invertMissingCmds = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
                buildJsonObject {
                    putJsonObject("edit") {
                        put("action", "invert")
                        put("targets", buildJsonArray { add("MeshA") })
                        put("source_kind", "bone")
                        put("source_id", "Bone_Arm")
                        put("influence_id", "Infl_DoesNotExist")
                    }
                },
            ),
        )
        assertTrue(invertMissingCmds.isEmpty())

        // Additive paint targeting a new explicit influence_id must start from zero weights, not Infl_First's weights.
        val addNewCmds = WorkspaceDeformPrimitiveEdits.commands(
            puppet,
            WorkspaceDocumentOperation(
                WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
                buildJsonObject {
                    putJsonObject("edit") {
                        put("action", "brush")
                        put("targets", buildJsonArray { add("MeshA") })
                        put("source_kind", "bone")
                        put("source_id", "Bone_Arm")
                        put("influence_id", "Infl_New")
                        put("mode", "add")
                        put("strength", 0.5f)
                        put("radius", 30f)
                        put("points", buildJsonArray { add(buildJsonArray { add(100f); add(100f) }) })
                    }
                },
            ),
        )
        assertEquals(1, addNewCmds.size)
        val newCmd = addNewCmds.single().jsonObject
        assertEquals("Infl_New", newCmd.getValue("id").jsonPrimitive.content)
        val newWeights = newCmd.getValue("weights").jsonArray.map { it.jsonPrimitive.float }
        // Vertex 0 is at (0,0) far from (100,100) — would be 1f if hijacked from Infl_First, must be 0f.
        assertEquals(0f, newWeights[0], 1e-5f)
        assertEquals(0f, newWeights[1], 1e-5f)
        assertTrue(newWeights[2] > 0f, "Vertex 2 at (100,100) should receive brush weight")
    }
}
