/** Verifies blend-shape lowering preserves unchanged inputs, folds bindings across IR nodes, and keeps authored blend draw orders. */
package example

import io.github.psd2live.algorithms.binding.BlendShapeLowering
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.RigIR
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class BlendShapeLoweringTest {
    @Test fun unchangedInputIsReusedAndCancellationDoesNotPublishAResult() {
        val source = RigIR(Canvas(0f, 0f), emptyList())
        val lowering = BlendShapeLowering({ _, _ -> error("No carrier is needed") })
        assertSame(source, lowering.lawful(source))
        assertFailsWith<CancellationException> {
            BlendShapeLowering({ _, _ -> error("No carrier is needed") }) {
                throw CancellationException()
            }.lawful(source)
        }
        assertSame(source, lowering.lawful(source))
    }

    @Test fun foldsRotationBonePartSurfaceSliceInfluenceAndUnkeyedWarpShapesWithoutMissedBindings() {
        val pAngle = io.github.psd2live.format.model.Parameter("ParamAngleZ", "Angle Z", -30f, 30f, 0f, blend = false)
        val meshGeom = io.github.psd2live.format.model.MeshGeometry(
            positions = io.github.psd2live.format.model.Floats.values(0.25f, 0.25f, 0.75f, 0.25f, 0.25f, 0.75f),
            uvs = io.github.psd2live.format.model.Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
            indices = io.github.psd2live.format.model.Ints.values(0, 1, 2),
        )
        val meshOffsets = io.github.psd2live.format.model.KeyGrid(
            axes = listOf(io.github.psd2live.format.model.KeyAxis("ParamAngleZ", io.github.psd2live.format.model.Floats.values(-30f, 0f, 30f))),
            cells = listOf(
                io.github.psd2live.format.model.KeyCell(io.github.psd2live.format.model.Ints.values(0), io.github.psd2live.format.model.MeshOffsets(io.github.psd2live.format.model.Floats.values(-0.05f, 0f, -0.05f, 0f, -0.05f, 0f))),
                io.github.psd2live.format.model.KeyCell(io.github.psd2live.format.model.Ints.values(1), io.github.psd2live.format.model.MeshOffsets(io.github.psd2live.format.model.Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
                io.github.psd2live.format.model.KeyCell(io.github.psd2live.format.model.Ints.values(2), io.github.psd2live.format.model.MeshOffsets(io.github.psd2live.format.model.Floats.values(0.05f, 0f, 0.05f, 0f, 0.05f, 0f))),
            ),
        )
        val rot = io.github.psd2live.format.model.Deformer.Rotation(
            id = "RotHead",
            name = "RotHead",
            parent = null,
            part = "PartHead",
            baseAngle = 0f,
            pivot = io.github.psd2live.format.model.KeyGrid.single(io.github.psd2live.format.model.Pivot(50f, 50f, 0f, 1f)),
            shapes = listOf(
                io.github.psd2live.format.model.BlendBinding(
                    parameter = "ParamAngleZ",
                    keys = io.github.psd2live.format.model.Floats.values(-30f, 0f, 30f),
                    neutralIndex = 1,
                    shapes = listOf(
                        io.github.psd2live.format.model.PivotShape(48f, 50f, -15f, 1f, false, false, 0.8f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
                        null,
                        io.github.psd2live.format.model.PivotShape(52f, 50f, 15f, 1f, false, false, 1f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
                    ),
                )
            ),
        )
        val warpUnkeyed = io.github.psd2live.format.model.Deformer.Warp(
            id = "WarpFace",
            name = "WarpFace",
            parent = "RotHead",
            part = "PartHead",
            rows = 1,
            columns = 1,
            bilinear = true,
            lattice = null,
            shapes = listOf(
                io.github.psd2live.format.model.BlendBinding(
                    parameter = "ParamAngleZ",
                    keys = io.github.psd2live.format.model.Floats.values(-30f, 0f, 30f),
                    neutralIndex = 1,
                    shapes = listOf(
                        null,
                        null,
                        io.github.psd2live.format.model.LatticeShape(io.github.psd2live.format.model.Floats.values(2f, 0f, 12f, 0f, 2f, 10f, 12f, 10f), 0.75f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
                    ),
                )
            ),
        )
        val bone = io.github.psd2live.format.model.Bone(
            id = "BoneNeck",
            name = "BoneNeck",
            restX = 50f,
            restY = 80f,
            restAngle = -90f,
            length = 20f,
            shapes = listOf(
                io.github.psd2live.format.model.BlendBinding(
                    parameter = "ParamAngleZ",
                    keys = io.github.psd2live.format.model.Floats.values(-30f, 0f, 30f),
                    neutralIndex = 1,
                    shapes = listOf(
                        io.github.psd2live.format.model.PivotShape(50f, 80f, -10f, 1f, false, false, 1f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
                        null,
                        io.github.psd2live.format.model.PivotShape(50f, 80f, 10f, 1f, false, false, 1f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
                    ),
                )
            ),
        )
        val influence = io.github.psd2live.format.model.DeformInfluence(
            source = io.github.psd2live.format.model.InfluenceSource.Bone("BoneNeck"),
            weights = io.github.psd2live.format.model.Floats.values(0.5f, 0.5f, 0.5f),
            blendMode = io.github.psd2live.format.model.InfluenceBlendMode.SKIN_LBS,
            localShapes = listOf(
                io.github.psd2live.format.model.BlendBinding(
                    parameter = "ParamAngleZ",
                    keys = io.github.psd2live.format.model.Floats.values(0f, 30f),
                    neutralIndex = 0,
                    shapes = listOf(null, io.github.psd2live.format.model.MeshShape(io.github.psd2live.format.model.Floats.values(0.02f, 0f, 0.02f, 0f, 0.02f, 0f), 500f, 1f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black)),
                )
            ),
            intensityModulators = listOf(
                io.github.psd2live.format.model.IntensityModulator(
                    base = 1f,
                    shapes = listOf(
                        io.github.psd2live.format.model.BlendBinding(
                            parameter = "ParamAngleZ",
                            keys = io.github.psd2live.format.model.Floats.values(0f, 30f),
                            neutralIndex = 0,
                            shapes = listOf(null, 0.5f),
                        )
                    ),
                )
            ),
        )
        val part = io.github.psd2live.format.model.Part(
            id = "PartHead",
            name = "Head",
            children = listOf(io.github.psd2live.format.model.ChildRef.MeshRef("MeshFace")),
            groupMode = io.github.psd2live.format.model.GroupMode.ISOLATED,
            shapes = listOf(
                io.github.psd2live.format.model.BlendBinding(
                    parameter = "ParamAngleZ",
                    keys = io.github.psd2live.format.model.Floats.values(0f, 30f),
                    neutralIndex = 0,
                    shapes = listOf(null, io.github.psd2live.format.model.PartShape(520f, 0.6f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black)),
                )
            ),
        )
        val slice = io.github.psd2live.format.model.SurfaceSlice(
            id = "SliceBrow",
            name = "SliceBrow",
            meshId = "MeshFace",
            indices = io.github.psd2live.format.model.Ints.values(0, 1, 2),
            shapes = listOf(
                io.github.psd2live.format.model.BlendBinding(
                    parameter = "ParamAngleZ",
                    keys = io.github.psd2live.format.model.Floats.values(0f, 30f),
                    neutralIndex = 0,
                    shapes = listOf(null, io.github.psd2live.format.model.PartShape(530f, 0.5f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black)),
                )
            ),
        )
        val ir = RigIR(
            canvas = Canvas(100f, 100f),
            parameters = listOf(pAngle),
            parts = listOf(part),
            rootChildren = listOf(io.github.psd2live.format.model.ChildRef.PartRef("PartHead")),
            deformers = listOf(rot, warpUnkeyed),
            meshes = listOf(
                io.github.psd2live.format.model.Mesh(
                    id = "MeshFace",
                    name = "Face",
                    parent = "WarpFace",
                    geometry = meshGeom,
                    offsets = meshOffsets,
                    influences = listOf(influence),
                )
            ),
            renderRoot = io.github.psd2live.format.model.RenderGroup(
                part = null,
                drawOrder = 500,
                children = listOf(io.github.psd2live.format.model.RenderGroup("PartHead", 500, listOf(io.github.psd2live.format.model.RenderMesh("MeshFace")), composite = io.github.psd2live.format.model.Composite())),
            ),
            bones = listOf(bone),
            surfaceSlices = listOf(slice),
        )

        val lowered = BlendShapeLowering({ _, name -> "${name}_Carrier" }).lawful(ir)
        kotlin.test.assertFalse(lowered.parameters.single().blend)
        kotlin.test.assertTrue(lowered.meshes.all { it.shapes.isEmpty() })
        kotlin.test.assertTrue(lowered.meshes.single().influences.single().localShapes.isEmpty())
        kotlin.test.assertTrue(lowered.meshes.single().influences.single().intensityModulators.single().shapes.isEmpty())
        kotlin.test.assertNotNull(lowered.meshes.single().influences.single().localOffsets)
        kotlin.test.assertNotNull(lowered.meshes.single().influences.single().intensityModulators.single().track)
        kotlin.test.assertTrue(lowered.deformers.all { (it as? io.github.psd2live.format.model.Deformer.Warp)?.shapes.orEmpty().isEmpty() && (it as? io.github.psd2live.format.model.Deformer.Rotation)?.shapes.orEmpty().isEmpty() })
        kotlin.test.assertNotNull((lowered.deformers.first { it.id == "WarpFace" } as io.github.psd2live.format.model.Deformer.Warp).lattice)
        kotlin.test.assertTrue(lowered.bones.single().shapes.isEmpty())
        kotlin.test.assertNotNull(lowered.bones.single().pivot)
        kotlin.test.assertTrue(lowered.parts.single().shapes.isEmpty())
        kotlin.test.assertTrue(io.github.psd2live.format.model.Channel.OPACITY in lowered.parts.single().channels)
        kotlin.test.assertTrue(lowered.surfaceSlices.single().shapes.isEmpty())
        kotlin.test.assertTrue(io.github.psd2live.format.model.Channel.OPACITY in lowered.surfaceSlices.single().channels)
    }

    @Test fun channelFoldingOnlyMergesAffectingBindingsAndBoundsGridExplosion() {
        val params = (0..16).map { i -> io.github.psd2live.format.model.Parameter("Param$i", "P$i", -1f, 1f, 0f, blend = false) }
        val geom = io.github.psd2live.format.model.MeshGeometry(
            positions = io.github.psd2live.format.model.Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
            uvs = io.github.psd2live.format.model.Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
            indices = io.github.psd2live.format.model.Ints.values(0, 1, 2),
        )
        val parts = params.mapIndexed { idx, p ->
            io.github.psd2live.format.model.Part(
                id = "Part$idx",
                name = "Part$idx",
                children = emptyList(),
                channels = mapOf(
                    io.github.psd2live.format.model.Channel.OPACITY to io.github.psd2live.format.model.KeyGrid(
                        listOf(io.github.psd2live.format.model.KeyAxis(p.id, io.github.psd2live.format.model.Floats.values(-1f, 0f, 1f))),
                        listOf(
                            io.github.psd2live.format.model.KeyCell(io.github.psd2live.format.model.Ints.values(0), io.github.psd2live.format.model.ChannelValue.Scalar(1f)),
                            io.github.psd2live.format.model.KeyCell(io.github.psd2live.format.model.Ints.values(1), io.github.psd2live.format.model.ChannelValue.Scalar(1f)),
                            io.github.psd2live.format.model.KeyCell(io.github.psd2live.format.model.Ints.values(2), io.github.psd2live.format.model.ChannelValue.Scalar(1f)),
                        ),
                    )
                ),
            )
        }
        val geoBindings = (0..15).map { i ->
            io.github.psd2live.format.model.BlendBinding(
                parameter = "Param$i",
                keys = io.github.psd2live.format.model.Floats.values(-1f, 0f, 1f),
                neutralIndex = 1,
                shapes = listOf(
                    io.github.psd2live.format.model.MeshShape(io.github.psd2live.format.model.Floats.values(-1f, 0f, -1f, 0f, -1f, 0f), 500f, 1f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
                    null,
                    io.github.psd2live.format.model.MeshShape(io.github.psd2live.format.model.Floats.values(1f, 0f, 1f, 0f, 1f, 0f), 500f, 1f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
                ),
            )
        }
        val opacityBinding = io.github.psd2live.format.model.BlendBinding(
            parameter = "Param16",
            keys = io.github.psd2live.format.model.Floats.values(-1f, 0f, 1f),
            neutralIndex = 1,
            shapes = listOf(
                io.github.psd2live.format.model.MeshShape(io.github.psd2live.format.model.Floats.values(0f, 0f, 0f, 0f, 0f, 0f), 500f, 0.25f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
                null,
                io.github.psd2live.format.model.MeshShape(io.github.psd2live.format.model.Floats.values(0f, 0f, 0f, 0f, 0f, 0f), 500f, 1f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black),
            ),
        )
        val ir = RigIR(
            canvas = Canvas(100f, 100f),
            parameters = params,
            parts = parts,
            meshes = listOf(
                io.github.psd2live.format.model.Mesh(
                    id = "MeshHero",
                    name = "Hero",
                    parent = null,
                    geometry = geom,
                    offsets = null,
                    shapes = geoBindings + opacityBinding,
                )
            ),
        )
        val lowered = BlendShapeLowering({ _, name -> "${name}_Warp" }).lawful(ir)
        val hero = lowered.meshes.single()
        val opacityTrack = kotlin.test.assertNotNull(hero.channels[io.github.psd2live.format.model.Channel.OPACITY])
        kotlin.test.assertEquals(listOf("Param16"), opacityTrack.axes.map { it.parameter })
    }

    @Test fun preservesAuthoredDrawOrderOnBlendShapeParametersWhileNormalizingOrdinaryBindings() {
        val authoredBlendParam = io.github.psd2live.format.model.Parameter(
            id = "ParamBlendDo",
            name = "Blend DrawOrder",
            min = 0f,
            max = 30f,
            default = 0f,
            blend = true,
            keys = io.github.psd2live.format.model.Floats.values(0f, 30f),
        )
        val ordinaryParam = io.github.psd2live.format.model.Parameter(
            id = "ParamGenerated",
            name = "Generated",
            min = 0f,
            max = 1f,
            default = 0f,
            blend = false,
        )
        val geom = io.github.psd2live.format.model.MeshGeometry(
            positions = io.github.psd2live.format.model.Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
            uvs = io.github.psd2live.format.model.Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
            indices = io.github.psd2live.format.model.Ints.values(0, 1, 2),
        )
        val authoredBinding = io.github.psd2live.format.model.BlendBinding(
            parameter = "ParamBlendDo",
            keys = io.github.psd2live.format.model.Floats.values(0f, 30f),
            neutralIndex = 0,
            shapes = listOf(
                null,
                io.github.psd2live.format.model.MeshShape(
                    deltas = io.github.psd2live.format.model.Floats.values(0f, 0f, 0f, 0f, 0f, 0f),
                    drawOrder = 400f,
                    opacity = 1f,
                    multiply = io.github.psd2live.format.model.Rgb.White,
                    screen = io.github.psd2live.format.model.Rgb.Black,
                ),
            ),
        )
        val generatedBinding = io.github.psd2live.format.model.BlendBinding(
            parameter = "ParamGenerated",
            keys = io.github.psd2live.format.model.Floats.values(0f, 1f),
            neutralIndex = 0,
            shapes = listOf(
                null,
                io.github.psd2live.format.model.MeshShape(
                    deltas = io.github.psd2live.format.model.Floats.values(1f, 0f, 1f, 0f, 1f, 0f),
                    drawOrder = 350f,
                    opacity = 1f,
                    multiply = io.github.psd2live.format.model.Rgb.White,
                    screen = io.github.psd2live.format.model.Rgb.Black,
                ),
            ),
        )
        // Purely authored blend-shape model must be returned untouched (identity-preserving).
        val authoredOnly = RigIR(
            canvas = Canvas(100f, 100f),
            parameters = listOf(authoredBlendParam),
            meshes = listOf(
                io.github.psd2live.format.model.Mesh(
                    id = "MeshAuthored",
                    name = "Authored",
                    parent = null,
                    geometry = geom,
                    offsets = null,
                    drawOrder = 500f,
                    shapes = listOf(authoredBinding),
                )
            ),
        )
        val loweredAuthored = BlendShapeLowering({ _, name -> "${name}_Warp" }).lawful(authoredOnly)
        assertSame(authoredOnly, loweredAuthored)
        kotlin.test.assertEquals(400f, loweredAuthored.meshes.single().shapes.single().shapes[1]?.drawOrder)

        // Mixed model: authored blend=true drawOrder is kept at 400f, ordinary blend=false is normalized to base 500f.
        val mixed = authoredOnly.copy(
            parameters = listOf(authoredBlendParam, ordinaryParam),
            meshes = listOf(authoredOnly.meshes.single().copy(shapes = listOf(authoredBinding, generatedBinding))),
        )
        val loweredMixed = BlendShapeLowering({ _, name -> "${name}_Warp" }).lawful(mixed)
        val shapesByParam = loweredMixed.meshes.single().shapes.associateBy { it.parameter }
        kotlin.test.assertEquals(400f, shapesByParam.getValue("ParamBlendDo").shapes[1]?.drawOrder)
        kotlin.test.assertEquals(500f, shapesByParam.getValue("ParamGenerated").shapes[1]?.drawOrder)
    }
}
