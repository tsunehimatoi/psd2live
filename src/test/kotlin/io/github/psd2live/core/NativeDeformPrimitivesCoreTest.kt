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
}
