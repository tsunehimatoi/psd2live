package io.github.psd2live.application

import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
