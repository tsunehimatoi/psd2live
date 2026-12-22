package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Glue
import io.github.psd2live.format.model.GluePair
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SurfaceSlice
import io.github.psd2live.format.model.Textures
import io.github.psd2live.targets.cubism.lowering.CubismBoneLowering
import io.github.psd2live.targets.cubism.lowering.CubismSliceLowering
import io.github.psd2live.targets.cubism.internal.IrDeformationEvaluator
import io.github.psd2live.targets.cubism.internal.canvasToParentSpaceFor
import io.github.psd2live.targets.cubism.internal.restMeshesToCanvasSpace
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.lowering.CubismInfluenceLowering
import io.github.psd2live.targets.cubism.lowering.CubismSeamLifter
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.moc3.Moc3ExportOptions
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CubismBidirectionalLoweringTest {
	private fun quadMesh(
		id: String,
		parent: String?,
		x0: Float = 0f,
		y0: Float = 0f,
		size: Float = 100f,
		offsets: KeyGrid<MeshOffsets>? = null,
		influences: List<DeformInfluence> = emptyList(),
		drawOrder: Float = 500f,
		opacity: Float = 1f,
	): Mesh = Mesh(
		id = id,
		name = id,
		parent = parent,
		geometry = MeshGeometry(
			positions = Floats.wrap(
				floatArrayOf(
					x0, y0,
					x0 + size, y0,
					x0 + size, y0 + size,
					x0, y0 + size,
				),
			),
			uvs = Floats.wrap(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)),
			indices = Ints.wrap(intArrayOf(0, 1, 2, 0, 2, 3)),
		),
		offsets = offsets,
		drawOrder = drawOrder,
		opacity = opacity,
		page = 0,
		influences = influences,
	)

	private fun rotationDeformer(
		id: String,
		paramId: String,
		minVal: Float = -30f,
		maxVal: Float = 30f,
		ox: Float = 0f,
		oy: Float = 0f,
		angleScale: Float = 1f,
	): Deformer.Rotation = Deformer.Rotation(
		id = id,
		name = id,
		parent = null,
		part = "PartMain",
		baseAngle = 0f,
		pivot = KeyGrid(
			axes = listOf(KeyAxis(paramId, Floats.wrap(floatArrayOf(minVal, 0f, maxVal)))),
			cells = listOf(
				KeyCell(Ints.wrap(intArrayOf(0)), Pivot(ox, oy, minVal * angleScale, 1f)),
				KeyCell(Ints.wrap(intArrayOf(1)), Pivot(ox, oy, 0f, 1f)),
				KeyCell(Ints.wrap(intArrayOf(2)), Pivot(ox, oy, maxVal * angleScale, 1f)),
			),
		),
	)

	private fun maxVertexError(a: FloatArray, b: FloatArray): Float {
		assertEquals(a.size, b.size)
		var maxErr = 0f
		for (i in a.indices) {
			val d = abs(a[i] - b[i])
			if (d > maxErr) maxErr = d
		}
		return maxErr
	}

	@Test
	fun seamLiftingAndMoc3RoundTripMatchesNonComplementaryDynamicAndLocalDeltas() {
		assertTrue(CubismInfluenceLowering.isCompatAvailable, "CubismInfluenceCompat should be discoverable")

		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
			Parameter("ParamIntensity", "ParamIntensity", 0f, 1f, 1f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 10f, oy = 20f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 80f, oy = 40f)

		// Mesh B also carries mesh-local keyform deltas on ParamB!
		val meshBOffsets = KeyGrid(
			axes = listOf(KeyAxis("ParamB", Floats.wrap(floatArrayOf(-30f, 0f, 30f)))),
			cells = listOf(
				KeyCell(Ints.wrap(intArrayOf(0)), MeshOffsets(Floats.wrap(floatArrayOf(-12f, 5f, -6f, 2f, 0f, 0f, 0f, 0f)))),
				KeyCell(Ints.wrap(intArrayOf(1)), MeshOffsets(Floats.wrap(FloatArray(8)))),
				KeyCell(Ints.wrap(intArrayOf(2)), MeshOffsets(Floats.wrap(floatArrayOf(15f, -7f, 8f, -3f, 0f, 0f, 0f, 0f)))),
			),
		)
		val meshA = quadMesh("MeshA", "RotA")
		val meshB = quadMesh("MeshB", "RotB", offsets = meshBOffsets)

		val intensityTrack: KeyGrid<ChannelValue> = KeyGrid(
			axes = listOf(KeyAxis("ParamIntensity", Floats.wrap(floatArrayOf(0f, 1f)))),
			cells = listOf(
				KeyCell(Ints.wrap(intArrayOf(0)), ChannelValue.Scalar(0.25f)),
				KeyCell(Ints.wrap(intArrayOf(1)), ChannelValue.Scalar(1f)),
			),
		)
		// Non-complementary weights (0.7 + 0.2 != 1.0, and 0.4 + 0.8 != 1.0) + dynamic intensity!
		val seam = CubismSeamRecord(
			id = "GlueAB",
			meshA = "MeshA",
			meshB = "MeshB",
			pairs = listOf(
				CubismSeamPair(0, 0, 0.7f, 0.2f),
				CubismSeamPair(1, 1, 0.4f, 0.8f),
			),
			channels = mapOf(Channel.GLUE_INTENSITY to intensityTrack),
			intensity = 1f,
		)

		val legacyIr = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA"), ChildRef.MeshRef("MeshB")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB),
			meshes = listOf(meshA, meshB),
			glues = listOf(seam.toLegacyGlue()),
		).withDerivedRenderRoot()

		// Lift seam into per-mesh independent INFL (zero glues in IR).
		val liftedIr = legacyIr.copy(
			meshes = CubismSeamLifter.lift(legacyIr.meshes, listOf(seam)),
			glues = emptyList(),
		)
		assertTrue(liftedIr.glues.isEmpty())
		assertTrue(liftedIr.meshes.all { it.influences.isNotEmpty() })

		// Round-trip lifted IR -> MOC3 (compat ON) -> read back -> MOC3 import (lifted again).
		val (mocBytes, _) = Moc3Export.write(
			liftedIr,
			RuntimeTarget.Cubism50.mocVersion(),
			options = Moc3ExportOptions(enableInfluenceCompat = true),
		)
		val readDoc = Moc3.read(mocBytes)
		assertEquals(1, readDoc.glues.size, "Reciprocal seam should round-trip as 1 Cubism Glue with zero proxy meshes")
		val reimportedIr = Moc3Import.toIr(readDoc, RuntimeTarget.Cubism50)
		assertTrue(reimportedIr.glues.isEmpty(), "Moc3Import must lift glues into INFL with zero IR glues")

		val testPoses = listOf(
			emptyMap(),
			mapOf("ParamA" to 30f, "ParamB" to -20f, "ParamIntensity" to 1f),
			mapOf("ParamA" to -15f, "ParamB" to 25f, "ParamIntensity" to 0.5f),
			mapOf("ParamA" to 10f, "ParamB" to 10f, "ParamIntensity" to 0f),
		)
		for (pose in testPoses) {
			val ref = IrDeformationEvaluator.evaluate(legacyIr, pose)
			val lifted = IrDeformationEvaluator.evaluate(liftedIr, pose)
			val rt = IrDeformationEvaluator.evaluate(reimportedIr, pose)
			for (id in listOf("MeshA", "MeshB")) {
				assertTrue(
					maxVertexError(ref.worldPositions.getValue(id), lifted.worldPositions.getValue(id)) < 1e-3f,
					"Lifted INFL diverged on $id at $pose",
				)
				assertTrue(
					maxVertexError(ref.worldPositions.getValue(id), rt.worldPositions.getValue(id)) < 1e-2f,
					"Round-trip MOC3 diverged on $id at $pose",
				)
			}
		}
	}

	@Test
	fun chainedSeamsLiftAndRoundTripLosslessly() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
			Parameter("ParamC", "ParamC", -30f, 30f, 0f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 0f, oy = 0f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 50f, oy = 0f)
		val rotC = rotationDeformer("RotC", "ParamC", ox = 100f, oy = 0f)
		val meshA = quadMesh("MeshA", "RotA")
		val meshB = quadMesh("MeshB", "RotB")
		val meshC = quadMesh("MeshC", "RotC")

		// Chain: G1(A <-> B) then G2(B <-> C) on the same vertex 0.
		val g1 = CubismSeamRecord("GlueAB", "MeshA", "MeshB", listOf(CubismSeamPair(0, 0, 0.5f, 0.6f)))
		val g2 = CubismSeamRecord("GlueBC", "MeshB", "MeshC", listOf(CubismSeamPair(0, 0, 0.4f, 0.7f)))

		val legacyIr = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA"), ChildRef.MeshRef("MeshB"), ChildRef.MeshRef("MeshC")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB, rotC),
			meshes = listOf(meshA, meshB, meshC),
			glues = listOf(g1.toLegacyGlue(), g2.toLegacyGlue()),
		).withDerivedRenderRoot()

		val liftedIr = legacyIr.copy(
			meshes = CubismSeamLifter.lift(legacyIr.meshes, listOf(g1, g2)),
			glues = emptyList(),
		)
		val (mocBytes, _) = Moc3Export.write(
			liftedIr,
			RuntimeTarget.Cubism50.mocVersion(),
			options = Moc3ExportOptions(enableInfluenceCompat = true),
		)
		val reimportedIr = Moc3Import.toIr(Moc3.read(mocBytes), RuntimeTarget.Cubism50)

		val poses = listOf(
			mapOf("ParamA" to 25f, "ParamB" to -15f, "ParamC" to 20f),
			mapOf("ParamA" to -30f, "ParamB" to 30f, "ParamC" to -10f),
		)
		for (pose in poses) {
			val ref = IrDeformationEvaluator.evaluate(legacyIr, pose)
			val lifted = IrDeformationEvaluator.evaluate(liftedIr, pose)
			val rt = IrDeformationEvaluator.evaluate(reimportedIr, pose)
			for (id in listOf("MeshA", "MeshB", "MeshC")) {
				assertTrue(maxVertexError(ref.worldPositions.getValue(id), lifted.worldPositions.getValue(id)) < 1e-3f)
				assertTrue(maxVertexError(ref.worldPositions.getValue(id), rt.worldPositions.getValue(id)) < 1e-2f)
			}
		}
	}

	@Test
	fun bakeFallbackEmitsZeroGluesWhenCompatDisabled() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 0f, oy = 0f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 80f, oy = 20f)
		val meshA = quadMesh(
			"MeshA",
			"RotA",
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.wrap(floatArrayOf(0.5f, 0.25f, 0f, 0f)),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB),
			meshes = listOf(meshA),
		).withDerivedRenderRoot()

		val lowered = Moc3Export.toMocDocument(ir, RuntimeTarget.Cubism50.mocVersion(), options = Moc3ExportOptions(enableInfluenceCompat = false))
		assertTrue(lowered.document.glues.isEmpty(), "Bake fallback must emit zero Cubism glues")

		val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(lowered.document)), RuntimeTarget.Cubism50)
		// Keyed corner poses must match closely.
		for (pose in listOf(
			emptyMap(),
			mapOf("ParamA" to 30f, "ParamB" to -30f),
			mapOf("ParamA" to -30f, "ParamB" to 30f),
		)) {
			val expected = IrDeformationEvaluator.evaluate(ir, pose).worldPositions.getValue("MeshA")
			val actual = IrDeformationEvaluator.evaluate(reimported, pose).worldPositions.getValue("MeshA")
			assertTrue(maxVertexError(expected, actual) < 0.05f, "Bake fallback error too high at $pose: ${maxVertexError(expected, actual)}")
		}
	}

	@Test
	fun nativeBoneAndSurfaceSliceLateLoweringWorksForCubism50And42() {
		val params = listOf(
			Parameter("ParamUpper", "Upper", -45f, 45f, 0f, blend = false),
			Parameter("ParamLower", "Lower", -45f, 45f, 0f, blend = true),
		)
		val boneUpper = Bone(
			id = "BoneUpper",
			name = "Upper",
			parent = null,
			part = "PartArm",
			restX = 0f,
			restY = 0f,
			restAngle = 0f,
			length = 60f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis("ParamUpper", Floats.wrap(floatArrayOf(-45f, 0f, 45f)))),
				cells = listOf(
					KeyCell(Ints.wrap(intArrayOf(0)), Pivot(0f, 0f, -45f, 1f)),
					KeyCell(Ints.wrap(intArrayOf(1)), Pivot(0f, 0f, 0f, 1f)),
					KeyCell(Ints.wrap(intArrayOf(2)), Pivot(0f, 0f, 45f, 1f)),
				),
			),
		)
		val boneLower = Bone(
			id = "BoneLower",
			name = "Lower",
			parent = "BoneUpper",
			part = "PartArm",
			restX = 0f,
			restY = 60f,
			restAngle = 0f,
			length = 60f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis("ParamLower", Floats.wrap(floatArrayOf(-45f, 0f, 45f)))),
				cells = listOf(
					KeyCell(Ints.wrap(intArrayOf(0)), Pivot(0f, 60f, -45f, 1f)),
					KeyCell(Ints.wrap(intArrayOf(1)), Pivot(0f, 60f, 0f, 1f)),
					KeyCell(Ints.wrap(intArrayOf(2)), Pivot(0f, 60f, 45f, 1f)),
				),
			),
		)
		val armMesh = quadMesh(
			id = "ArmHost",
			parent = null,
			x0 = -10f,
			y0 = 0f,
			size = 100f,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.Bone("BoneUpper"),
					weights = Floats.wrap(floatArrayOf(1f, 1f, 0.25f, 0.25f)),
					blendMode = InfluenceBlendMode.SKIN_DQS,
				),
				DeformInfluence(
					source = InfluenceSource.Bone("BoneLower"),
					weights = Floats.wrap(floatArrayOf(0f, 0f, 0.75f, 0.75f)),
					blendMode = InfluenceBlendMode.SKIN_DQS,
				),
			),
		)
		val sliceFront = SurfaceSlice(
			id = "ArmFront",
			name = "ArmFront",
			meshId = "ArmHost",
			indices = Ints.wrap(intArrayOf(0, 1, 2)),
			part = "PartArm",
			drawOrder = 600f,
			page = 0,
		)
		val sliceBack = SurfaceSlice(
			id = "ArmBack",
			name = "ArmBack",
			meshId = "ArmHost",
			indices = Ints.wrap(intArrayOf(0, 2, 3)),
			part = "PartArm",
			drawOrder = 400f,
			page = 0,
		)

		val ir = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartArm", "Arm", listOf(ChildRef.MeshRef("ArmFront"), ChildRef.MeshRef("ArmBack")))),
			rootChildren = listOf(ChildRef.PartRef("PartArm")),
			bones = listOf(boneUpper, boneLower),
			meshes = listOf(armMesh),
			surfaceSlices = listOf(sliceFront, sliceBack),
		).withDerivedRenderRoot()

		// Cubism 5.0: should lower bones -> RotationDeformers, slices -> 2 ArtMeshes, and preserve BlendShapes.
		val doc50 = Moc3Export.toMocDocument(ir, RuntimeTarget.Cubism50.mocVersion()).document
		assertEquals(2, doc50.deformers.size, "Both native bones should lower to RotationDeformers")
		assertEquals(2, doc50.artMeshes.size, "Both SurfaceSlices should expand to matching-topology ArtMeshes")
		assertEquals(setOf("ArmFront", "ArmBack"), doc50.artMeshes.map { it.id }.toSet())

		val reimported50 = Moc3Import.toIr(Moc3.read(Moc3.write(doc50)), RuntimeTarget.Cubism50)
		for (pose in listOf(
			emptyMap(),
			mapOf("ParamUpper" to 30f, "ParamLower" to 0f),
			mapOf("ParamUpper" to 0f, "ParamLower" to 45f),
			mapOf("ParamUpper" to -30f, "ParamLower" to -45f),
		)) {
			val expected = IrDeformationEvaluator.evaluate(ir, pose).worldPositions.getValue("ArmFront")
			val actualFront = IrDeformationEvaluator.evaluate(reimported50, pose).worldPositions.getValue("ArmFront")
			val actualBack = IrDeformationEvaluator.evaluate(reimported50, pose).worldPositions.getValue("ArmBack")
			assertTrue(maxVertexError(expected, actualFront) < 0.5f, "Bone lowering error too high at $pose: ${maxVertexError(expected, actualFront)}")
			assertTrue(maxVertexError(actualFront, actualBack) < 1e-4f, "Expanded slices must have zero drift")
		}

		// Cubism 4.2: should downgrade cleanly to regular keyforms with no crash and valid moc3 bytes.
		val doc42 = Moc3Export.toMocDocument(ir, RuntimeTarget.Cubism42.mocVersion()).document
		assertEquals(2, doc42.deformers.size)
		assertEquals(2, doc42.artMeshes.size)
		assertTrue(Moc3.write(doc42).isNotEmpty())
	}

	@Test
	fun sliceLoweringKeepsVisibleSliceOnHiddenHostAndPreservesSliceShapes() {
		val paramBlend = Parameter("ParamFade", "Fade", 0f, 1f, 0f, blend = true)
		val hiddenHost = quadMesh("Host", null, drawOrder = 500f, opacity = 1f).copy(visible = false)
		val sliceShape = BlendBinding(
			parameter = "ParamFade",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(null, PartShape(drawOrder = 720f, opacity = 0.25f, multiply = Rgb.White, screen = Rgb.Black)),
		)
		val slice = SurfaceSlice(
			id = "SliceFront",
			name = "SliceFront",
			meshId = "Host",
			indices = Ints.values(0, 1, 2),
			part = "PartMain",
			drawOrder = 600f,
			opacity = 1f,
			visible = true,
			page = 0,
			shapes = listOf(sliceShape),
		)
		val ir = RigIR(
			canvas = Canvas(512f, 512f),
			parameters = listOf(paramBlend),
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("SliceFront")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			meshes = listOf(hiddenHost),
			surfaceSlices = listOf(slice),
		).withDerivedRenderRoot()

		val lowered = CubismSliceLowering.lower(ir)
		val expanded = lowered.meshes.single { it.id == "SliceFront" }
		assertTrue(expanded.visible, "Visible slice on hidden host buffer must remain visible after lowering")
		assertEquals(1, expanded.shapes.size)
		val eval = IrDeformationEvaluator.evaluate(lowered, mapOf("ParamFade" to 1f))
		assertEquals(720f, eval.drawOrder.getValue("SliceFront"), 1e-3f)
		assertEquals(0.25f, eval.opacity.getValue("SliceFront"), 1e-3f)
	}

	@Test
	fun boneLoweringConvertsMeshShapesPreservesOldParentMotionAndReportsAxisTruncation() {
		val params = listOf(
			Parameter("ParamOldRot", "OldRot", -30f, 30f, 0f),
			Parameter("ParamBoneA", "BoneA", -30f, 30f, 0f),
			Parameter("ParamBoneB", "BoneB", -30f, 30f, 0f),
			Parameter("ParamBoneC", "BoneC", -30f, 30f, 0f),
			Parameter("ParamBoneD", "BoneD", -30f, 30f, 0f),
			Parameter("ParamExpr", "Expr", 0f, 1f, 0f, blend = true),
		)
		// Old parent rotation deformer at baseAngle = 90 degrees (rotated coordinate frame!).
		val oldParent = Deformer.Rotation(
			id = "OldRot",
			name = "OldRot",
			parent = null,
			part = "PartMain",
			baseAngle = 90f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis("ParamOldRot", Floats.values(-30f, 0f, 30f))),
				cells = listOf(
					KeyCell(Ints.values(0), Pivot(100f, 100f, -20f, 1f)),
					KeyCell(Ints.values(1), Pivot(100f, 100f, 0f, 1f)),
					KeyCell(Ints.values(2), Pivot(100f, 100f, 20f, 1f)),
				),
			),
		)
		fun mkBone(id: String, parent: String?, paramId: String, rx: Float) = Bone(
			id = id,
			name = id,
			parent = parent,
			part = "PartMain",
			restX = rx,
			restY = 100f,
			restAngle = 0f,
			length = 40f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis(paramId, Floats.values(-30f, 0f, 30f))),
				cells = listOf(
					KeyCell(Ints.values(0), Pivot(rx, 100f, -25f, 1f)),
					KeyCell(Ints.values(1), Pivot(rx, 100f, 0f, 1f)),
					KeyCell(Ints.values(2), Pivot(rx, 100f, 25f, 1f)),
				),
			),
		)
		val boneA = mkBone("BoneA", null, "ParamBoneA", 100f)
		val boneB = mkBone("BoneB", "BoneA", "ParamBoneB", 40f)
		val shape = BlendBinding(
			parameter = "ParamExpr",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(
				null,
				MeshShape(
					deltas = Floats.values(10f, 0f, 10f, 0f, 0f, 0f, 0f, 0f),
					drawOrder = 500f,
					opacity = 1f,
					multiply = Rgb.White,
					screen = Rgb.Black,
				),
			),
		)
		val mesh = quadMesh(
			id = "Skinned",
			parent = "OldRot",
			x0 = 0f,
			y0 = 0f,
			size = 50f,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("BoneA"), Floats.values(1f, 1f, 0.5f, 0.5f), InfluenceBlendMode.SKIN_LBS),
				DeformInfluence(InfluenceSource.Bone("BoneB"), Floats.values(0f, 0f, 0.5f, 0.5f), InfluenceBlendMode.SKIN_LBS),
			),
		).copy(shapes = listOf(shape))

		val ir = RigIR(
			canvas = Canvas(512f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("Skinned")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(oldParent),
			bones = listOf(boneA, boneB),
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		val notices = ArrayList<ExportNotice>()
		val lowered = CubismBoneLowering.lower(ir, RuntimeTarget.Cubism50, notices)

		// 1. Existing mesh.shapes must be space-converted from OldRot (90 deg) into BoneA (0 deg).
		val expectedExpr = IrDeformationEvaluator.evaluate(ir, mapOf("ParamExpr" to 1f)).worldPositions.getValue("Skinned")
		val actualExpr = IrDeformationEvaluator.evaluate(lowered, mapOf("ParamExpr" to 1f)).worldPositions.getValue("Skinned")
		assertTrue(maxVertexError(expectedExpr, actualExpr) < 0.5f, "BlendShape space conversion error: ${maxVertexError(expectedExpr, actualExpr)}")

		// 2. Old non-bone parent deformer motion (ParamOldRot) must be preserved in corrective grid.
		val expectedOldRot = IrDeformationEvaluator.evaluate(ir, mapOf("ParamOldRot" to 30f)).worldPositions.getValue("Skinned")
		val actualOldRot = IrDeformationEvaluator.evaluate(lowered, mapOf("ParamOldRot" to 30f)).worldPositions.getValue("Skinned")
		assertTrue(maxVertexError(expectedOldRot, actualOldRot) < 0.5f, "Old parent deformer motion lost: ${maxVertexError(expectedOldRot, actualOldRot)}")

		// 3. More than 3 moving grid parameters must emit KeyformAxesTruncated notice.
		val boneC = mkBone("BoneC", "BoneB", "ParamBoneC", 40f)
		val boneD = mkBone("BoneD", "BoneC", "ParamBoneD", 40f)
		val manyAxisMesh = mesh.copy(
			influences = mesh.influences + listOf(
				DeformInfluence(InfluenceSource.Bone("BoneC"), Floats.values(0f, 0.2f, 0.2f, 0f), InfluenceBlendMode.SKIN_LBS),
				DeformInfluence(InfluenceSource.Bone("BoneD"), Floats.values(0f, 0f, 0.1f, 0.1f), InfluenceBlendMode.SKIN_LBS),
			),
		)
		val manyIr = ir.copy(bones = listOf(boneA, boneB, boneC, boneD), meshes = listOf(manyAxisMesh))
		val truncNotices = ArrayList<ExportNotice>()
		CubismBoneLowering.lower(manyIr, RuntimeTarget.Cubism50, truncNotices)
		assertTrue(
			truncNotices.any { it is ExportNotice.UnsupportedChange && it.reason is ExportNoticeReason.KeyformAxesTruncated },
			"Expected KeyformAxesTruncated notice when >3 grid axes exist, got $truncNotices",
		)
	}

	@Test
	fun moc3ArtMeshLoweringDoesNotWarnNoAtlasPageBoundWhenBoundViaTexturesBindings() {
		val mesh = quadMesh("BoundViaMap", null).copy(page = -1)
		val ir = RigIR(
			canvas = Canvas(256f, 256f),
			parameters = emptyList(),
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("BoundViaMap")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			meshes = listOf(mesh),
			textures = Textures(bindings = mapOf("BoundViaMap" to 0)),
		).withDerivedRenderRoot()

		val exported = Moc3Export.toMocDocument(ir, RuntimeTarget.Cubism50.mocVersion())
		assertTrue(
			exported.report.notices.none { it is ExportNotice.UnsupportedChange && it.reason == ExportNoticeReason.NoAtlasPageBound },
			"Bound mesh must not emit NoAtlasPageBound: ${exported.report.notices}",
		)
		assertEquals(0, exported.document.artMeshes.single().textureIndex)
	}
}
