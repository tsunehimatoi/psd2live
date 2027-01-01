/**
 * Regression tests for Cubism lowering across bones, influences, slices, glue, and blend shapes.
 */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.AdvancedIR
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Glue
import io.github.psd2live.format.model.GluePair
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.HitAreaIR
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SurfaceSlice
import io.github.psd2live.format.model.Textures
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.targets.cubism.cmo3.Cmo3AtlasUndedup
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.lowering.CubismBoneLowering
import io.github.psd2live.targets.cubism.lowering.CubismInfluenceBakeFallback
import io.github.psd2live.targets.cubism.lowering.CubismInfluenceLowering
import io.github.psd2live.targets.cubism.lowering.CubismSliceLowering
import io.github.psd2live.targets.cubism.moc3.Moc3ExportOptions
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeKeyform
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CubismLoweringRegressionTest {
	private fun quadMesh(
		id: String,
		parent: String? = null,
		x0: Float = 0f,
		y0: Float = 0f,
		size: Float = 100f,
		offsets: KeyGrid<MeshOffsets>? = null,
		shapes: List<BlendBinding<MeshShape>> = emptyList(),
		influences: List<DeformInfluence> = emptyList(),
		channels: Map<Channel, KeyGrid<ChannelValue>> = emptyMap(),
		drawOrder: Float = 500f,
		opacity: Float = 1f,
		multiply: Rgb = Rgb.White,
		screen: Rgb = Rgb.Black,
		page: Int = 0,
		maskedBy: List<String> = emptyList(),
	): Mesh = Mesh(
		id = id,
		name = id,
		parent = parent,
		maskedBy = maskedBy,
		geometry = MeshGeometry(
			positions = Floats.values(
				x0, y0,
				x0 + size, y0,
				x0 + size, y0 + size,
				x0, y0 + size,
			),
			uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
			indices = Ints.values(0, 1, 2, 0, 2, 3),
		),
		offsets = offsets,
		channels = channels,
		drawOrder = drawOrder,
		opacity = opacity,
		multiply = multiply,
		screen = screen,
		page = page,
		shapes = shapes,
		influences = influences,
	)

	private fun rotationDeformer(
		id: String,
		paramId: String,
		ox: Float = 0f,
		oy: Float = 0f,
		minVal: Float = -30f,
		maxVal: Float = 30f,
	): Deformer.Rotation = Deformer.Rotation(
		id = id,
		name = id,
		parent = null,
		part = "PartMain",
		baseAngle = 0f,
		pivot = KeyGrid(
			axes = listOf(KeyAxis(paramId, Floats.values(minVal, 0f, maxVal))),
			cells = listOf(
				KeyCell(Ints.values(0), Pivot(ox, oy, minVal, 1f)),
				KeyCell(Ints.values(1), Pivot(ox, oy, 0f, 1f)),
				KeyCell(Ints.values(2), Pivot(ox, oy, maxVal, 1f)),
			),
		),
	)

	private fun scalarTrack(paramId: String, v0: Float, v1: Float, k0: Float = 0f, k1: Float = 1f): KeyGrid<ChannelValue> =
		KeyGrid(
			axes = listOf(KeyAxis(paramId, Floats.values(k0, k1))),
			cells = listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(v0)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(v1)),
			),
		)

	private fun maxErr(a: FloatArray, b: FloatArray): Float {
		assertEquals(a.size, b.size)
		var m = 0f
		for (i in a.indices) {
			val d = abs(a[i] - b[i])
			if (d > m) m = d
		}
		return m
	}

	// ---- 2a. CubismInfluenceCompat: preserve inf.intensity when intensityChannels is non-empty ----

	@Test
	fun compatPreservesBaseIntensityWithDynamicChannelsAcrossAllPaths() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
			Parameter("ParamI", "ParamI", 0f, 1f, 1f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 0f, oy = 0f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 80f, oy = 40f)
		val track = scalarTrack("ParamI", 0.2f, 1f)

		// 1. Reciprocal pairing (Step 1): distinct infA.intensity=0.5f and infB.intensity=0.3f with track.
		val meshA = quadMesh(
			"MeshA",
			"RotA",
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.values(0.8f, 0.4f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0, 1),
					intensity = 0.5f,
					intensityChannels = listOf(track),
					groupId = "G_Recip",
					order = 0,
				),
			),
		)
		val meshB = quadMesh(
			"MeshB",
			"RotB",
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotA"),
					weights = Floats.values(0.6f, 0.5f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0, 1),
					intensity = 0.3f,
					intensityChannels = listOf(track),
					groupId = "G_Recip",
					order = 0,
				),
			),
		)
		// 2. One-way partner (Step 2 tryOneWayPartner): MeshC influenced by MeshD with intensity=0.4f + track.
		val meshD = quadMesh("MeshD", "RotB", x0 = 200f, y0 = 0f)
		val meshC = quadMesh(
			"MeshC",
			"RotA",
			x0 = 200f,
			y0 = 0f,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.values(0.75f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					intensity = 0.4f,
					intensityChannels = listOf(track),
				),
			),
		)
		// 3. Hidden proxy (Step 2): MeshE has an influence with no matching partner mesh, intensity=0.6f + track,
		//    plus a zero-intensity dynamic influence that must be ignored cleanly.
		val meshE = quadMesh(
			"MeshE",
			"RotA",
			x0 = -150f,
			y0 = 20f,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.values(0.7f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					sourceRestPositions = Floats.values(-120f, 35f),
					intensity = 0.6f,
					intensityChannels = listOf(track),
				),
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.values(0.9f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					sourceRestPositions = Floats.values(50f, 50f),
					intensity = 0f,
					intensityChannels = listOf(track),
				),
			),
		)

		// 4. Chained Step 1.5 (reconstructGroupedSeamChains): dynamic influence with base intensity=0.5f + track.
		val meshF = quadMesh("MeshF", "RotA", x0 = 300f, y0 = 0f)
		val meshG = quadMesh(
			"MeshG",
			"RotB",
			x0 = 300f,
			y0 = 0f,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotA"),
					weights = Floats.values(0.5f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					groupId = "G_Chain0",
					order = 0,
				),
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotA"),
					weights = Floats.values(0.4f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					intensity = 0.5f,
					intensityChannels = listOf(track),
					groupId = "G_Chain1",
					order = 1,
				),
			),
		)

		val ir = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(
				Part(
					"PartMain",
					"Main",
					listOf("MeshA", "MeshB", "MeshC", "MeshD", "MeshE", "MeshF", "MeshG").map(ChildRef::MeshRef),
				),
			),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB),
			meshes = listOf(meshA, meshB, meshC, meshD, meshE, meshF, meshG),
		).withDerivedRenderRoot()

		val doc = Moc3Export.toMocDocument(ir, MocVersion.V50, options = Moc3ExportOptions(enableInfluenceCompat = true)).document
		val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(doc)), RuntimeTarget.Cubism50)

		for (pose in listOf(
			mapOf("ParamA" to 25f, "ParamB" to -20f, "ParamI" to 1f),
			mapOf("ParamA" to -30f, "ParamB" to 25f, "ParamI" to 0.5f),
			mapOf("ParamA" to 15f, "ParamB" to 20f, "ParamI" to 0f),
		)) {
			val expected = IrDeformationEvaluator.evaluate(ir, pose)
			val actual = IrDeformationEvaluator.evaluate(reimported, pose)
			for (id in listOf("MeshA", "MeshB", "MeshC", "MeshD", "MeshE", "MeshF", "MeshG")) {
				val err = maxErr(expected.worldPositions.getValue(id), actual.worldPositions.getValue(id))
				assertTrue(err < 1e-2f, "Intensity*channel mismatch on $id at $pose: err=$err")
			}
		}
	}

	/** Under a warp the tolerance for a partner is 0.001 of it, so a mesh lying beside the partner fits too: the nearest one is meant. */
	@Test
	fun compatPairsPaintedWeightsWithTheNearestMesh() {
		val warp = Deformer.Warp(
			"Warp", "Warp", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
			lattice = KeyGrid.single(LatticePoints(Floats.values(0f, 0f, 3000f, 0f, 0f, 3000f, 3000f, 3000f))),
		)
		val rest = floatArrayOf(0.5f, 0.5f, 0.51f, 0.5f, 0.51f, 0.51f)
		fun mesh(id: String, parent: String?, positions: FloatArray, influences: List<DeformInfluence> = emptyList()) = Mesh(
			id, id, parent, geometry = MeshGeometry(Floats.of(positions), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2)), offsets = null, influences = influences,
		)
		val painted = DeformInfluence(InfluenceSource.DeformerChain("Warp"), Floats.values(0.75f), InfluenceBlendMode.WEIGHTED_SUM, Ints.values(1), sourceRestPositions = Floats.values(0.51f, 0.5f))
		val ir = RigIR(
			canvas = Canvas(3000f, 3000f), parameters = emptyList(), deformers = listOf(warp),
			meshes = listOf(
				mesh("Arm", null, floatArrayOf(1500f, 1500f, 1530f, 1500f, 1530f, 1530f), listOf(painted)),
				mesh("Beside", "Warp", FloatArray(6) { rest[it] + if (it % 2 == 0) 0.0005f else 0f }),
				mesh("Hand", "Warp", rest),
			),
		)
		val seam = CubismInfluenceLowering.lower(ir, RuntimeTarget.Cubism50, enableCompat = true, notices = ArrayList()).seams.single()
		assertEquals("Hand", seam.meshB)
		assertEquals(listOf(1 to 1), seam.pairs.map { it.vertexA to it.vertexB })
	}

	// ---- 2b. CubismInfluenceCompat: static + dynamic shared-vertex factorization ----

	@Test
	fun compatStaticBeforeDynamicOnSharedVertexMatchesAtZeroAndNonZeroIntensity() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
			Parameter("ParamC", "ParamC", -30f, 30f, 0f),
			Parameter("ParamI", "ParamI", 0f, 1f, 0f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 0f, oy = 0f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 60f, oy = 10f)
		val rotC = rotationDeformer("RotC", "ParamC", ox = -40f, oy = 80f)
		val track = scalarTrack("ParamI", 0f, 1f)

		// Static influence listed BEFORE dynamic influence on the exact same vertex 0 (sum = 0.7 <= 1.0).
		val meshFactorable = quadMesh(
			"MeshFactorable",
			"RotA",
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.values(0.4f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
				),
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotC"),
					weights = Floats.values(0.3f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					intensity = 1f,
					intensityChannels = listOf(track),
				),
			),
		)
		// Static + dynamic on the same vertex where sum = 1.2 > 1.0 -> must route cleanly to bake fallback.
		val meshOverweight = quadMesh(
			"MeshOverweight",
			"RotA",
			x0 = 50f,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.values(0.6f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
				),
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotC"),
					weights = Floats.values(0.6f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					intensity = 1f,
					intensityChannels = listOf(track),
				),
			),
		)

		val ir = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshFactorable"), ChildRef.MeshRef("MeshOverweight")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB, rotC),
			meshes = listOf(meshFactorable, meshOverweight),
		).withDerivedRenderRoot()

		val doc = Moc3Export.toMocDocument(ir, MocVersion.V50, options = Moc3ExportOptions(enableInfluenceCompat = true)).document
		val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(doc)), RuntimeTarget.Cubism50)

		for (pose in listOf(
			mapOf("ParamA" to 30f, "ParamB" to -30f, "ParamC" to 30f, "ParamI" to 0f),
			mapOf("ParamA" to 30f, "ParamB" to -30f, "ParamC" to 30f, "ParamI" to 0.5f),
			mapOf("ParamA" to 30f, "ParamB" to -30f, "ParamC" to 30f, "ParamI" to 1f),
			mapOf("ParamA" to -30f, "ParamB" to 30f, "ParamC" to -30f, "ParamI" to 0f),
		)) {
			val expected = IrDeformationEvaluator.evaluate(ir, pose)
			val actual = IrDeformationEvaluator.evaluate(reimported, pose)
			val errF = maxErr(expected.worldPositions.getValue("MeshFactorable"), actual.worldPositions.getValue("MeshFactorable"))
			assertTrue(errF < 1e-2f, "Factorable static+dynamic diverged at $pose: err=$errF")
		}
		// Overweight mesh falls back to 3-axis bake: verify default & corner pose at I=0/1.
		val poseZeroI = mapOf("ParamA" to 30f, "ParamB" to -30f, "ParamC" to 0f, "ParamI" to 0f)
		val errZero = maxErr(
			IrDeformationEvaluator.evaluate(ir, poseZeroI).worldPositions.getValue("MeshOverweight"),
			IrDeformationEvaluator.evaluate(reimported, poseZeroI).worldPositions.getValue("MeshOverweight"),
		)
		assertTrue(errZero < 0.05f, "Overweight static+dynamic bake diverged at I=0: err=$errZero")
	}

	// ---- 2c. CubismInfluenceCompat: no double-deformation on partial consume & no BlendShapes on Cubism 4.x ----

	@Test
	fun compatBakeFallbackDoesNotDoubleDeformConsumedSeamAndRespectsCubism40NoBlendShapes() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
			Parameter("ParamBlend", "ParamBlend", 0f, 1f, 0f, blend = true),
			Parameter("ParamI1", "ParamI1", 0f, 1f, 1f),
			Parameter("ParamI2", "ParamI2", 0f, 1f, 1f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 0f, oy = 0f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 80f, oy = 20f)
		val rotBlend = Deformer.Rotation(
			id = "RotBlend",
			name = "RotBlend",
			parent = null,
			part = "PartMain",
			baseAngle = 0f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis("ParamBlend", Floats.values(0f, 1f))),
				cells = listOf(
					KeyCell(Ints.values(0), Pivot(40f, 40f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(40f, 40f, 30f, 1f)),
				),
			),
		)
		val track1 = scalarTrack("ParamI1", 0f, 1f)
		val track2 = scalarTrack("ParamI2", 0f, 1f)

		// MeshA has:
		//  - Influence 0 on vertex 0: reciprocal seam with MeshB (consumed in Step 1!)
		//  - Influences 1 & 2 on vertex 1: overlapping dynamic influences (triggers fallbackMeshIds!)
		val meshA = quadMesh(
			"MeshA",
			"RotA",
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.values(0.5f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					groupId = "G_V0",
					order = 0,
				),
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotBlend"),
					weights = Floats.values(0.4f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(1),
					intensityChannels = listOf(track1),
				),
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotBlend"),
					weights = Floats.values(0.3f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(1),
					sourceRestPositions = Floats.values(120f, 10f),
					intensityChannels = listOf(track2),
				),
			),
		)
		val meshB = quadMesh(
			"MeshB",
			"RotB",
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotA"),
					weights = Floats.values(0.5f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					groupId = "G_V0",
					order = 0,
				),
			),
		)

		val ir = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA"), ChildRef.MeshRef("MeshB")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB, rotBlend),
			meshes = listOf(meshA, meshB),
		).withDerivedRenderRoot()

		// 1. Cubism 4.0 target (no MeshWarpBlendShapes) must NOT emit BlendShapes on MeshA during fallback bake.
		val notices40 = ArrayList<ExportNotice>()
		val lowered40 = CubismInfluenceLowering.lower(ir, RuntimeTarget.Cubism40, enableCompat = true, notices = notices40)
		val meshA40 = lowered40.ir.meshes.single { it.id == "MeshA" }
		assertTrue(meshA40.shapes.isEmpty(), "Cubism 4.0 fallback bake must not emit BlendShapes, got ${meshA40.shapes}")
		assertEquals(1, lowered40.seams.size, "Step 1 reciprocal seam on vertex 0 must be preserved")

		// 2. Vertex 0 must NOT be double-deformed (baked + seam) on Cubism 5.0 OR 4.0!
		val doc50 = Moc3Export.toMocDocument(ir, MocVersion.V50, options = Moc3ExportOptions(enableInfluenceCompat = true)).document
		val reimported50 = Moc3Import.toIr(Moc3.read(Moc3.write(doc50)), RuntimeTarget.Cubism50)
		for (pose in listOf(
			mapOf("ParamA" to 30f, "ParamB" to -30f, "ParamBlend" to 0f, "ParamI1" to 1f, "ParamI2" to 1f),
			mapOf("ParamA" to 0f, "ParamB" to -30f, "ParamBlend" to 1f, "ParamI1" to 1f, "ParamI2" to 1f),
		)) {
			val exp50 = IrDeformationEvaluator.evaluate(ir, pose).worldPositions.getValue("MeshA")
			val act50 = IrDeformationEvaluator.evaluate(reimported50, pose).worldPositions.getValue("MeshA")
			// Check vertex 0 (seam) specifically for zero double-deformation!
			assertEquals(exp50[0], act50[0], 0.05f, "Vertex 0 X double-deformed at $pose")
			assertEquals(exp50[1], act50[1], 0.05f, "Vertex 0 Y double-deformed at $pose")
			// Check vertex 1 (baked) as well.
			assertEquals(exp50[2], act50[2], 0.05f, "Vertex 1 X bake mismatch at $pose")
			assertEquals(exp50[3], act50[3], 0.05f, "Vertex 1 Y bake mismatch at $pose")
		}
	}

	// ---- 2d. CubismInfluenceCompat: tryPairReciprocal rejects mismatched localOffsets/localShapes ----

	@Test
	fun compatReciprocalPairingRejectsMismatchedLocalOffsets() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
		)
		val rotA = rotationDeformer("RotA", "ParamA")
		val rotB = rotationDeformer("RotB", "ParamB", ox = 80f, oy = 0f)

		val infALocalOffsets = KeyGrid(
			axes = listOf(KeyAxis("ParamB", Floats.values(-30f, 0f, 30f))),
			cells = listOf(
				KeyCell(Ints.values(0), MeshOffsets(Floats.values(-25f, 10f))),
				KeyCell(Ints.values(1), MeshOffsets(Floats.values(0f, 0f))),
				KeyCell(Ints.values(2), MeshOffsets(Floats.values(25f, -10f))),
			),
		)
		// MeshB has NO offsets, so infA.localOffsets does NOT match MeshB!
		val meshA = quadMesh(
			"MeshA",
			"RotA",
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotB"),
					weights = Floats.values(0.6f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					localOffsets = infALocalOffsets,
					groupId = "G_Mismatch",
					order = 0,
				),
			),
		)
		val meshB = quadMesh(
			"MeshB",
			"RotB",
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotA"),
					weights = Floats.values(0.4f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					groupId = "G_Mismatch",
					order = 0,
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA"), ChildRef.MeshRef("MeshB")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB),
			meshes = listOf(meshA, meshB),
		).withDerivedRenderRoot()

		val doc = Moc3Export.toMocDocument(ir, MocVersion.V50, options = Moc3ExportOptions(enableInfluenceCompat = true)).document
		// Must not emit a direct MeshA<->MeshB seam that drops infA.localOffsets.
		assertTrue(doc.artMeshes.any { it.id.startsWith("__p2l_proxy_") }, "Expected hidden proxy when localOffsets mismatch partner mesh")

		val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(doc)), RuntimeTarget.Cubism50)
		val pose = mapOf("ParamA" to 20f, "ParamB" to 30f)
		val errA = maxErr(
			IrDeformationEvaluator.evaluate(ir, pose).worldPositions.getValue("MeshA"),
			IrDeformationEvaluator.evaluate(reimported, pose).worldPositions.getValue("MeshA"),
		)
		val errB = maxErr(
			IrDeformationEvaluator.evaluate(ir, pose).worldPositions.getValue("MeshB"),
			IrDeformationEvaluator.evaluate(reimported, pose).worldPositions.getValue("MeshB"),
		)
		assertTrue(errA < 1e-2f, "MeshA diverged when localOffsets mismatched: err=$errA")
		assertTrue(errB < 1e-2f, "MeshB diverged when localOffsets mismatched: err=$errB")
	}

	// ---- 3a & 3b. CubismBoneLowering: channel default references & non-rest default pose rebasing ----

	@Test
	fun boneLoweringUsesDefaultEvaluatedChannelReferencesForBlendShapes() {
		val params = listOf(
			Parameter("ParamChan", "ParamChan", 0f, 1f, 0f),
			Parameter("ParamBoneBlend", "ParamBoneBlend", -30f, 30f, 0f, blend = true),
		)
		val boneUpper = Bone("BoneUpper", "Upper", restX = 0f, restY = 0f, restAngle = 0f, length = 50f)
		val boneLower = Bone(
			id = "BoneLower",
			name = "Lower",
			parent = "BoneUpper",
			restX = 0f,
			restY = 50f,
			restAngle = 0f,
			length = 50f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis("ParamBoneBlend", Floats.values(-30f, 0f, 30f))),
				cells = listOf(
					KeyCell(Ints.values(0), Pivot(0f, 50f, -30f, 1f)),
					KeyCell(Ints.values(1), Pivot(0f, 50f, 0f, 1f)),
					KeyCell(Ints.values(2), Pivot(0f, 50f, 30f, 1f)),
				),
			),
		)
		val defaultMultiply = Rgb(0.8f, 0.7f, 0.6f)
		val defaultScreen = Rgb(0.1f, 0.2f, 0.3f)
		val mesh = quadMesh(
			id = "Arm",
			parent = null,
			drawOrder = 500f, // differs from default channel value 700f!
			opacity = 1f, // differs from default channel value 0.6f!
			multiply = Rgb.White, // differs from default channel value (0.8, 0.7, 0.6)!
			screen = Rgb.Black, // differs from default channel value (0.1, 0.2, 0.3)!
			channels = mapOf(
				Channel.DRAW_ORDER to scalarTrack("ParamChan", 700f, 800f),
				Channel.OPACITY to scalarTrack("ParamChan", 0.6f, 0.9f),
				Channel.MULTIPLY_COLOR to KeyGrid(
					axes = listOf(KeyAxis("ParamChan", Floats.values(0f, 1f))),
					cells = listOf(
						KeyCell(Ints.values(0), ChannelValue.Color(defaultMultiply)),
						KeyCell(Ints.values(1), ChannelValue.Color(Rgb.White)),
					),
				),
				Channel.SCREEN_COLOR to KeyGrid(
					axes = listOf(KeyAxis("ParamChan", Floats.values(0f, 1f))),
					cells = listOf(
						KeyCell(Ints.values(0), ChannelValue.Color(defaultScreen)),
						KeyCell(Ints.values(1), ChannelValue.Color(Rgb.Black)),
					),
				),
			),
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("BoneUpper"), Floats.values(1f, 1f, 0.5f, 0.5f), InfluenceBlendMode.SKIN_LBS),
				DeformInfluence(InfluenceSource.Bone("BoneLower"), Floats.values(0f, 0f, 0.5f, 0.5f), InfluenceBlendMode.SKIN_LBS),
			),
		)
		val ir = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("Arm")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			bones = listOf(boneUpper, boneLower),
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		val lowered = CubismBoneLowering.lower(ir, RuntimeTarget.Cubism50)
		val loweredMesh = lowered.meshes.single { it.id == "Arm" }
		val blendBinding = loweredMesh.shapes.single { it.parameter == "ParamBoneBlend" }
		val nonNeutral = blendBinding.shapes.filterNotNull()
		assertTrue(nonNeutral.isNotEmpty())
		for (s in nonNeutral) {
			assertEquals(700f, s.drawOrder, 1e-4f)
			assertEquals(0.6f, s.opacity, 1e-4f)
			assertEquals(defaultMultiply, s.multiply)
			assertEquals(defaultScreen, s.screen)
		}

		// Verify Moc3BlendShapeLowering emits zero spurious drawOrder/opacity/color deltas.
		val doc = Moc3Export.toMocDocument(ir, MocVersion.V50).document
		val mocBs = doc.blendShapes.single()
		for (kf in mocBs.keyforms) {
			val meshKf = (kf as BlendShapeKeyform.Mesh).form
			assertEquals(0f, meshKf.drawOrder, 1e-4f)
			assertEquals(0f, meshKf.opacity, 1e-4f)
			meshKf.multiplyColor?.let { c ->
				assertEquals(0f, c.r, 1e-4f)
				assertEquals(0f, c.g, 1e-4f)
				assertEquals(0f, c.b, 1e-4f)
			}
			meshKf.screenColor?.let { c ->
				assertEquals(0f, c.r, 1e-4f)
				assertEquals(0f, c.g, 1e-4f)
				assertEquals(0f, c.b, 1e-4f)
			}
		}
	}

	@Test
	fun boneLoweringRebasesExistingShapesWithNonRestBoneDefaultPoseAndMergesBoneBlendParam() {
		val params = listOf(
			Parameter("ParamBoneA", "BoneA", -45f, 45f, 15f), // non-zero default!
			Parameter("ParamBoneBlend", "BoneBlend", 0f, 1f, 0f, blend = true),
			Parameter("ParamExpr", "Expr", 0f, 1f, 0f, blend = true),
		)
		// BoneA's default parameter pose (ParamBoneA=15) differs significantly from restX/restY/restAngle!
		val boneA = Bone(
			id = "BoneA",
			name = "BoneA",
			restX = 0f,
			restY = 0f,
			restAngle = 0f,
			length = 60f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis("ParamBoneA", Floats.values(-45f, 15f, 45f))),
				cells = listOf(
					KeyCell(Ints.values(0), Pivot(30f, -20f, -15f, 1.1f)),
					KeyCell(Ints.values(1), Pivot(60f, -40f, 35f, 1.3f)),
					KeyCell(Ints.values(2), Pivot(80f, -50f, 65f, 1.4f)),
				),
			),
		)
		// BoneB moves on ParamBoneBlend (which ALSO drives an existing MeshShape on the mesh!).
		val boneB = Bone(
			id = "BoneB",
			name = "BoneB",
			parent = "BoneA",
			restX = 0f,
			restY = 60f,
			restAngle = 0f,
			length = 50f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis("ParamBoneBlend", Floats.values(0f, 1f))),
				cells = listOf(
					KeyCell(Ints.values(0), Pivot(0f, 60f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(0f, 60f, 45f, 1f)),
				),
			),
		)
		val existingOffsets = KeyGrid.single(MeshOffsets(Floats.values(8f, -5f, 4f, 2f, 0f, 0f, -3f, 6f)))
		val shapeExpr = BlendBinding(
			parameter = "ParamExpr",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(
				null,
				MeshShape(
					deltas = Floats.values(18f, -5f, 14f, 12f, 0f, 0f, -3f, 6f),
					drawOrder = 500f,
					opacity = 1f,
					multiply = Rgb.White,
					screen = Rgb.Black,
				),
			),
		)
		val shapeOnBoneParam = BlendBinding(
			parameter = "ParamBoneBlend",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(
				null,
				MeshShape(
					deltas = Floats.values(8f, -5f, 4f, 2f, 15f, -10f, -3f, 6f),
					drawOrder = 550f,
					opacity = 0.8f,
					multiply = Rgb.White,
					screen = Rgb.Black,
				),
			),
		)
		val mesh = quadMesh(
			id = "Skinned",
			parent = null,
			offsets = existingOffsets,
			shapes = listOf(shapeExpr, shapeOnBoneParam),
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("BoneA"), Floats.values(1f, 1f, 0.25f, 0.25f), InfluenceBlendMode.SKIN_DQS),
				DeformInfluence(InfluenceSource.Bone("BoneB"), Floats.values(0f, 0f, 0.75f, 0.75f), InfluenceBlendMode.SKIN_DQS),
			),
		)
		val ir = RigIR(
			canvas = Canvas(512f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("Skinned")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			bones = listOf(boneA, boneB),
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		val lowered = CubismBoneLowering.lower(ir, RuntimeTarget.Cubism50)
		for (pose in listOf(
			emptyMap(),
			mapOf("ParamExpr" to 1f),
			mapOf("ParamBoneBlend" to 1f),
			mapOf("ParamBoneA" to 45f, "ParamExpr" to 1f),
		)) {
			val expected = IrDeformationEvaluator.evaluate(ir, pose).worldPositions.getValue("Skinned")
			val actual = IrDeformationEvaluator.evaluate(lowered, pose).worldPositions.getValue("Skinned")
			val err = maxErr(expected, actual)
			assertTrue(err < 0.25f, "Rebased/merged BlendShape diverged at $pose: err=$err")
		}
		val evalBlend = IrDeformationEvaluator.evaluate(lowered, mapOf("ParamBoneBlend" to 1f))
		assertEquals(550f, evalBlend.drawOrder.getValue("Skinned"), 1e-3f)
		assertEquals(0.8f, evalBlend.opacity.getValue("Skinned"), 1e-3f)
	}

	// ---- 4a. CubismSliceLowering: preserve explicit slice binding & rewrite composite/hitAreas ----

	@Test
	fun sliceLoweringPreservesExplicitSliceTextureBindingAndRewritesPartMaskAndHitAreas() {
		// Host1 is NOT placed in parts/rootChildren -> gets replaced by SliceA, SliceB.
		val host1 = quadMesh("Host1", null, page = 0)
		// Host2 IS placed in PartMain -> rendered alongside SliceKeep, NOT replaced!
		val host2 = quadMesh("Host2", null, page = 0)
		val maskConsumerMesh = quadMesh("Consumer", null, maskedBy = listOf("Host1", "Host2"))

		val sliceA = SurfaceSlice(
			id = "SliceA",
			name = "SliceA",
			meshId = "Host1",
			indices = Ints.values(0, 1, 2),
			part = "PartMain",
			page = -1, // must pick up explicit textures.bindings["SliceA"] == 2, NOT hostPage == 0!
		)
		val sliceB = SurfaceSlice(
			id = "SliceB",
			name = "SliceB",
			meshId = "Host1",
			indices = Ints.values(0, 2, 3),
			part = "PartMain",
			page = -1, // no explicit binding -> falls back to hostPage == 0.
		)
		val sliceKeep = SurfaceSlice(
			id = "SliceKeep",
			name = "SliceKeep",
			meshId = "Host2",
			indices = Ints.values(0, 1, 2),
			part = "PartMain",
			page = 0,
		)

		val ir = RigIR(
			canvas = Canvas(512f, 512f),
			parameters = emptyList(),
			parts = listOf(
				Part("PartMain", "Main", listOf(ChildRef.MeshRef("Host2"), ChildRef.MeshRef("Consumer"))),
				Part(
					id = "PartMasked",
					name = "Masked",
					children = emptyList(),
					groupMode = GroupMode.ISOLATED,
					composite = Composite(maskedBy = listOf("Host1", "Host2")),
				),
			),
			rootChildren = listOf(ChildRef.PartRef("PartMain"), ChildRef.PartRef("PartMasked")),
			meshes = listOf(host1, host2, maskConsumerMesh),
			surfaceSlices = listOf(sliceA, sliceB, sliceKeep),
			textures = Textures(bindings = mapOf("Host1" to 0, "Host2" to 0, "SliceA" to 2)),
			hitAreas = listOf(HitAreaIR("HitTop", "Top", listOf("Host1", "Host2"))),
			advanced = AdvancedIR(hitAreas = listOf(HitAreaIR("HitAdv", "Adv", listOf("Host1")))),
		).withDerivedRenderRoot()

		val lowered = CubismSliceLowering.lower(ir)
		val loweredSliceA = lowered.meshes.single { it.id == "SliceA" }
		val loweredSliceB = lowered.meshes.single { it.id == "SliceB" }
		assertEquals(2, loweredSliceA.page, "Explicit textures.bindings[slice.id] must not be clobbered by hostPage")
		assertEquals(2, lowered.textures.bindings["SliceA"])
		assertEquals(0, loweredSliceB.page, "Unbound slice must fall back to hostPage")

		// Mesh.maskedBy: Host1 replaced by SliceA, SliceB; Host2 (not replaced) kept as Host2!
		assertEquals(listOf("SliceA", "SliceB", "Host2"), lowered.meshes.single { it.id == "Consumer" }.maskedBy)
		// Part.composite.maskedBy rewritten!
		assertEquals(listOf("SliceA", "SliceB", "Host2"), lowered.parts.single { it.id == "PartMasked" }.composite.maskedBy)
		// ir.hitAreas and ir.advanced.hitAreas rewritten!
		assertEquals(listOf("SliceA", "SliceB", "Host2"), lowered.hitAreas.single().meshes)
		assertEquals(listOf("SliceA", "SliceB"), lowered.advanced.hitAreas.single().meshes)
	}

	// ---- 4b. CubismInfluenceLowering.bakeSingleMesh: merge colliding blend shapes & adjust existing shapes ----

	@Test
	fun bakeSingleMeshMergesCollidingBlendShapesAdjustsDefaultShiftedShapesAndHonorsSupportsBlendShapes() {
		val params = listOf(
			Parameter("ParamBlend", "ParamBlend", 0f, 1f, 0f, blend = true),
			Parameter("ParamExpr", "ParamExpr", 0f, 1f, 0f, blend = true),
		)
		val rotBlend = Deformer.Rotation(
			id = "RotBlend",
			name = "RotBlend",
			parent = null,
			part = "PartMain",
			baseAngle = 0f,
			pivot = KeyGrid(
				axes = listOf(KeyAxis("ParamBlend", Floats.values(0f, 1f))),
				cells = listOf(
					KeyCell(Ints.values(0), Pivot(50f, 50f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(50f, 50f, 30f, 1f)),
				),
			),
		)
		val existingOnBlend = BlendBinding(
			parameter = "ParamBlend",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(
				null,
				MeshShape(
					deltas = Floats.values(10f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
					drawOrder = 650f,
					opacity = 0.7f,
					multiply = Rgb.White,
					screen = Rgb.Black,
				),
			),
		)
		val existingExpr = BlendBinding(
			parameter = "ParamExpr",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(
				null,
				MeshShape(
					deltas = Floats.values(0f, 0f, 12f, -8f, 0f, 0f, 0f, 0f),
					drawOrder = 500f,
					opacity = 1f,
					multiply = Rgb.White,
					screen = Rgb.Black,
				),
			),
		)
		// Mesh has:
		//  - Static influence shifting default pose of vertex 1 toward (140, 20) (shifts newOffsets default!)
		//  - Dynamic influence on ParamBlend (collides with existingOnBlend!)
		val mesh = quadMesh(
			id = "BakedMesh",
			parent = null,
			shapes = listOf(existingOnBlend, existingExpr),
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain(null),
					weights = Floats.values(0.5f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(1),
					sourceRestPositions = Floats.values(140f, 20f),
				),
				DeformInfluence(
					source = InfluenceSource.DeformerChain("RotBlend"),
					weights = Floats.values(0.5f, 0f, 0.5f, 0f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(512f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("BakedMesh")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotBlend),
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		// 1. supportsBlendShapes = true: merges ParamBlend (not skipped!) and adjusts ParamExpr for newOffsets shift.
		val baked50 = ir.copy(
			meshes = listOf(CubismInfluenceBakeFallback.bakeSingleMesh(ir, mesh, supportsBlendShapes = true)),
		)
		for (pose in listOf(
			emptyMap(),
			mapOf("ParamBlend" to 1f),
			mapOf("ParamExpr" to 1f),
		)) {
			val expected = IrDeformationEvaluator.evaluate(ir, pose).worldPositions.getValue("BakedMesh")
			val actual = IrDeformationEvaluator.evaluate(baked50, pose).worldPositions.getValue("BakedMesh")
			val err = maxErr(expected, actual)
			assertTrue(err < 1e-2f, "bakeSingleMesh diverged at $pose: err=$err")
		}
		val evalBlend = IrDeformationEvaluator.evaluate(baked50, mapOf("ParamBlend" to 1f))
		assertEquals(650f, evalBlend.drawOrder.getValue("BakedMesh"), 1e-3f)
		assertEquals(0.7f, evalBlend.opacity.getValue("BakedMesh"), 1e-3f)

		// 2. supportsBlendShapes = false: does NOT create any new BlendBinding for ParamBlend (bakes into offsets).
		val meshNoShapes = mesh.copy(shapes = emptyList())
		val irNoShapes = ir.copy(meshes = listOf(meshNoShapes))
		val bakedMesh42 = CubismInfluenceBakeFallback.bakeSingleMesh(irNoShapes, meshNoShapes, supportsBlendShapes = false)
		assertTrue(bakedMesh42.shapes.isEmpty(), "supportsBlendShapes=false must not emit BlendShapes")
		val baked42 = irNoShapes.copy(meshes = listOf(bakedMesh42))
		for (pose in listOf(emptyMap(), mapOf("ParamBlend" to 1f))) {
			val expected = IrDeformationEvaluator.evaluate(irNoShapes, pose).worldPositions.getValue("BakedMesh")
			val actual = IrDeformationEvaluator.evaluate(baked42, pose).worldPositions.getValue("BakedMesh")
			assertTrue(maxErr(expected, actual) < 1e-2f, "Cubism 4.x bake diverged at $pose")
		}
	}

	@Test
	fun cubismIrEvalHonorsIntensityModulatorsAndBoneLoweringSkipsDisabledBones() {
		val pMorph = Parameter("ParamMorph", "Morph", 0f, 1f, 0f, blend = true)
		val pRot = Parameter("ParamRot", "Rot", -1f, 1f, 0f)
		val mod = io.github.psd2live.format.model.IntensityModulator(
			base = 0f,
			shapes = listOf(
				BlendBinding(
					parameter = "ParamMorph",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, 1f),
				),
			),
		)
		val disabledBone = Bone(
			id = "DisabledBone",
			name = "Disabled",
			restX = 50f,
			restY = 50f,
			length = 40f,
			pivot = KeyGrid(
				listOf(KeyAxis("ParamRot", Floats.values(-1f, 0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(50f, 50f, -45f, 1f)),
					KeyCell(Ints.values(1), Pivot(50f, 50f, 0f, 1f)),
					KeyCell(Ints.values(2), Pivot(50f, 50f, 45f, 1f)),
				),
			),
			enabled = false,
		)
		val mesh = quadMesh(
			"ModMesh",
			parent = null,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain(null),
					weights = Floats.values(1f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0),
					intensity = 1f,
					intensityModulators = listOf(mod),
					sourceRestPositions = Floats.values(40f, 0f),
				),
				DeformInfluence(
					source = InfluenceSource.Bone("DisabledBone"),
					weights = Floats.values(1f, 1f, 1f, 1f),
					blendMode = InfluenceBlendMode.SKIN_LBS,
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(256f, 256f),
			parameters = listOf(pMorph, pRot),
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("ModMesh")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			meshes = listOf(mesh),
			bones = listOf(disabledBone),
		).withDerivedRenderRoot()

		val at0 = IrDeformationEvaluator.evaluate(ir, mapOf("ParamMorph" to 0f)).worldPositions.getValue("ModMesh")
		val at1 = IrDeformationEvaluator.evaluate(ir, mapOf("ParamMorph" to 1f)).worldPositions.getValue("ModMesh")
		assertEquals(0f, at0[0], 1e-4f)
		assertEquals(40f, at1[0], 1e-4f)

		// Disabled bone must not be lowered into a Rotation deformer.
		val lowered = CubismBoneLowering.lower(ir, RuntimeTarget.Cubism50)
		assertTrue(lowered.deformers.none { it.id == "DisabledBone" })
		assertTrue(lowered.bones.isEmpty())
	}

	@Test
	fun moc3V4StripsSeamBlendShapesAndEmitsFeatureStrippedNotice() {
		val pBlend = Parameter("ParamBlend", "Blend", 0f, 1f, 0f, blend = true)
		val mA = quadMesh("MeshA", null, x0 = 0f, y0 = 0f, size = 50f)
		val mB = quadMesh("MeshB", null, x0 = 50f, y0 = 0f, size = 50f)
		val mod = io.github.psd2live.format.model.IntensityModulator(
			base = 0.5f,
			shapes = listOf(
				BlendBinding(
					parameter = "ParamBlend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, 1f),
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(256f, 256f),
			parameters = listOf(pBlend),
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA"), ChildRef.MeshRef("MeshB")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			meshes = listOf(
				mA.copy(
					influences = listOf(
						DeformInfluence(
							source = InfluenceSource.DeformerChain(null),
							weights = Floats.values(0.5f),
							blendMode = InfluenceBlendMode.WEIGHTED_SUM,
							vertexIndices = Ints.values(1),
							intensity = 1f,
							intensityModulators = listOf(mod),
							sourceRestPositions = Floats.values(50f, 0f),
							groupId = "seam1",
						),
					),
				),
				mB.copy(
					influences = listOf(
						DeformInfluence(
							source = InfluenceSource.DeformerChain(null),
							weights = Floats.values(0.5f),
							blendMode = InfluenceBlendMode.WEIGHTED_SUM,
							vertexIndices = Ints.values(0),
							intensity = 1f,
							intensityModulators = listOf(mod),
							sourceRestPositions = Floats.values(50f, 0f),
							groupId = "seam1",
						),
					),
				),
			),
		).withDerivedRenderRoot()

		val (bytes, report) = Moc3Export.write(ir, MocVersion.V42)
		assertTrue(bytes.isNotEmpty())
		assertTrue(
			report.notices.any { it is ExportNotice.FeatureStripped && it.feature == RuntimeFeature.ExtendedBlendShapes },
			"v4.2 export must report stripped ExtendedBlendShapes on seam records: notices=${report.notices}",
		)
	}

	@Test
	fun influenceBakeFallbackEmitsKeyformAxesTruncatedWhenExceedingThreeGridAxes() {
		val params = (1..4).map { i -> Parameter("P$i", "P$i", -1f, 1f, 0f) }
		val rotChain = params.mapIndexed { idx, p ->
			Deformer.Rotation(
				id = "Rot$idx",
				name = "Rot$idx",
				parent = if (idx == 0) null else "Rot${idx - 1}",
				part = "PartMain",
				baseAngle = 0f,
				pivot = KeyGrid(
					listOf(KeyAxis(p.id, Floats.values(-1f, 0f, 1f))),
					listOf(
						KeyCell(Ints.values(0), Pivot(0f, 0f, -10f, 1f)),
						KeyCell(Ints.values(1), Pivot(0f, 0f, 0f, 1f)),
						KeyCell(Ints.values(2), Pivot(0f, 0f, 10f, 1f)),
					),
				),
			)
		}
		val mesh = Mesh(
			id = "InfluencedMesh",
			name = "InfluencedMesh",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 40f, 0f, 40f, 40f, 0f, 40f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
				indices = Ints.values(0, 1, 2, 0, 2, 3),
			),
			offsets = null,
			page = 0,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("Rot3"),
					weights = Floats.values(1f, 1f, 1f, 1f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(256f, 256f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("InfluencedMesh")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = rotChain,
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		val notices = ArrayList<ExportNotice>()
		CubismInfluenceBakeFallback.lower(ir, RuntimeTarget.Cubism50, notices)
		val trunc = notices.filterIsInstance<ExportNotice.UnsupportedChange>()
			.firstOrNull { it.subject == "InfluencedMesh" && it.reason is ExportNoticeReason.KeyformAxesTruncated }
		assertTrue(trunc != null, "Expected KeyformAxesTruncated notice from CubismInfluenceBakeFallback, got $notices")
		val reason = trunc.reason as ExportNoticeReason.KeyformAxesTruncated
		assertEquals(3, reason.maxAxes)
		assertEquals(1, reason.droppedParameterIds.size)
		assertEquals(ExportEntityCategory.Drawable, trunc.category)
	}

	@Test
	fun parameterRepeatPreservedAcrossCubism30And42Exports() {
		val pLoop = Parameter("ParamLoop", "Loop", -30f, 30f, 0f, repeat = true)
		val mesh = Mesh(
			id = "LoopMesh",
			name = "LoopMesh",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
				indices = Ints.values(0, 1, 2, 0, 2, 3),
			),
			offsets = KeyGrid(
				listOf(KeyAxis("ParamLoop", Floats.values(-30f, 0f, 30f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(-10f, 0f, -10f, 0f, -10f, 0f, -10f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.wrap(FloatArray(8)))),
					KeyCell(Ints.values(2), MeshOffsets(Floats.values(10f, 0f, 10f, 0f, 10f, 0f, 10f, 0f))),
				),
			),
			page = 0,
		)
		val ir = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = listOf(pLoop),
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("LoopMesh")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		for (ver in listOf(MocVersion.V30, MocVersion.V33, MocVersion.V40, MocVersion.V42, MocVersion.V50)) {
			val (bytes, report) = Moc3Export.write(ir, ver)
			assertTrue(
				report.notices.none { it is ExportNotice.FeatureStripped && it.feature == RuntimeFeature.ParameterRepeat },
				"ParameterRepeat must not be stripped on $ver: ${report.notices}",
			)
			val reimported = Moc3Import.fromMocDocument(Moc3.read(bytes), null)
			assertTrue(
				reimported.parameters.single { it.id == "ParamLoop" }.repeat,
				"ParamLoop.repeat must round-trip intact through $ver",
			)
		}
	}

	@Test
	fun chainedStaticAndDynamicSeamsWithTransitive100PercentReplacementReconstructWithoutProxies() {
		// Topology:
		//   order 0 (static): MeshAnchor <-> MeshMid (v0: w=(0.5, 0.5), v1: w=(0.0, 1.0) 100% replaces MeshMid.v1)
		//   order 1 (static): MeshSideA <-> MeshMid (v0: w=(0.5, 0.5), v1: w=(0.5, 0.5) touching 100%-replaced MeshMid.v1)
		//   order 2 (static): MeshSideB <-> MeshMid (v0: w=(1.0, 0.0), v1: w=(1.0, 0.0) one-way onto 100%-replaced MeshMid.v1)
		//   order 3 (dynamic): MeshCap <-> MeshMid (v0: w=(1.0, 0.0), v1: w=(1.0, 0.0))
		// Lifting produces transitive order-0 entries on MeshSideA, MeshSideB, and MeshCap.
		// Lowering must disambiguate reciprocal order-0 endpoints and recover static indirect pairs
		// with zero proxy meshes and zero baking approximation.
		val pMove = Parameter("ParamMove", "Move", -1f, 1f, 0f)
		val pMix = Parameter("ParamMix", "Mix", 0f, 1f, 0f)
		fun rot(id: String, dx: Float, dy: Float) = Deformer.Rotation(
			id = id,
			name = id,
			parent = null,
			part = "PartMain",
			baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("ParamMove", Floats.values(-1f, 0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(-dx, -dy, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(0f, 0f, 0f, 1f)),
					KeyCell(Ints.values(2), Pivot(dx, dy, 0f, 1f)),
				),
			),
		)
		val deformers = listOf(
			rot("RotAnchor", 20f, 0f),
			rot("RotMid", 0f, 20f),
			rot("RotSideA", -15f, 10f),
			rot("RotSideB", 12f, -18f),
			rot("RotCap", -8f, -12f),
		)
		fun quad(id: String, parent: String) = Mesh(
			id = id,
			name = id,
			parent = parent,
			geometry = MeshGeometry(
				positions = Floats.values(10f, 10f, 40f, 10f, 40f, 40f, 10f, 40f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
				indices = Ints.values(0, 1, 2, 0, 2, 3),
			),
			offsets = null,
			page = 0,
		)
		val meshes = listOf(
			quad("MeshAnchor", "RotAnchor"),
			quad("MeshMid", "RotMid"),
			quad("MeshSideA", "RotSideA"),
			quad("MeshSideB", "RotSideB"),
			quad("MeshCap", "RotCap"),
		)
		val dynGrid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("ParamMix", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(0.2f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(1.0f)),
			),
		)
		val glues = listOf(
			Glue(
				id = "SeamAnchorMid",
				meshA = "MeshAnchor",
				meshB = "MeshMid",
				pairs = listOf(GluePair(0, 0, 0.5f, 0.5f), GluePair(1, 1, 0f, 1f)),
			),
			Glue(
				id = "SeamSideAMid",
				meshA = "MeshSideA",
				meshB = "MeshMid",
				pairs = listOf(GluePair(0, 0, 0.5f, 0.5f), GluePair(1, 1, 0.5f, 0.5f)),
			),
			Glue(
				id = "SeamSideBMid",
				meshA = "MeshSideB",
				meshB = "MeshMid",
				pairs = listOf(GluePair(0, 0, 1f, 0f), GluePair(1, 1, 1f, 0f)),
			),
			Glue(
				id = "SeamCapMid",
				meshA = "MeshCap",
				meshB = "MeshMid",
				pairs = listOf(GluePair(0, 0, 1f, 0f), GluePair(1, 1, 1f, 0f)),
				channels = mapOf(Channel.GLUE_INTENSITY to dynGrid),
			),
		)
		val baseIr = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = listOf(pMove, pMix),
			parts = listOf(Part("PartMain", "Main", meshes.map { ChildRef.MeshRef(it.id) })),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = deformers,
			meshes = meshes,
			glues = glues,
		).withDerivedRenderRoot()

		// Export -> import lifts glues into canonical influences, then re-export lowers them via CubismInfluenceCompat.
		val (firstBytes, _) = Moc3Export.write(baseIr, MocVersion.V42)
		val liftedIr = Moc3Import.fromMocDocument(Moc3.read(firstBytes), null)
		val (rtBytes, _) = Moc3Export.write(liftedIr, MocVersion.V42)
		val rtIr = Moc3Import.fromMocDocument(Moc3.read(rtBytes), null)

		assertTrue(
			rtIr.meshes.none { it.id.startsWith("__p2l_proxy_") },
			"Chained static+dynamic seams must reconstruct without hidden proxy meshes, got ${rtIr.meshes.map { it.id }}",
		)
		for (m in rtIr.meshes) {
			assertTrue(m.offsets?.axes.orEmpty().isEmpty(), "Mesh ${m.id} must not fall back to keyform baking, got axes=${m.offsets?.axes}")
		}
		for (pose in listOf(
			mapOf("ParamMove" to -1f, "ParamMix" to 0f),
			mapOf("ParamMove" to 0.37f, "ParamMix" to 0.63f),
			mapOf("ParamMove" to 1f, "ParamMix" to 1f),
		)) {
			val ea = IrDeformationEvaluator.evaluate(liftedIr, pose)
			val eb = IrDeformationEvaluator.evaluate(rtIr, pose)
			for (m in meshes) {
				val va = ea.worldPositions.getValue(m.id)
				val vb = eb.worldPositions.getValue(m.id)
				for (i in va.indices) {
					assertTrue(
						kotlin.math.abs(va[i] - vb[i]) < 1e-3f,
						"Mismatch on ${m.id}[$i] at $pose: orig=${va[i]} rt=${vb[i]}",
					)
				}
			}
		}
	}

	@Test
	fun cmo3AtlasUndedupPreservesBilinearBorderTexelsForInteriorAndBoundaryPatches() {
		val pageW = 64
		val pageH = 64
		val rgba = ByteArray(pageW * pageH * 4)
		for (y in 0 until pageH) {
			for (x in 0 until pageW) {
				val o = (y * pageW + x) * 4
				// Distinct color gradient + full opacity across the whole source page so any bilinear bleed
				// into a transparent gutter or wrong neighbor shows up immediately.
				rgba[o] = (20 + x * 3).coerceIn(0, 255).toByte()
				rgba[o + 1] = (30 + y * 3).coerceIn(0, 255).toByte()
				rgba[o + 2] = 180.toByte()
				rgba[o + 3] = 255.toByte()
			}
		}
		val sourcePage = RasterImage(pageW, pageH, rgba)
		val sourceAtlasPage = Cmo3Conversion.AtlasPage(PngCodec.write(sourcePage), pageW, pageH)

		fun uvQuad(id: String, posOffsetX: Float, u0: Float, v0: Float, u1: Float, v1: Float): Mesh =
			Mesh(
				id = id,
				name = id,
				parent = null,
				geometry = MeshGeometry(
					positions = Floats.values(
						posOffsetX, 0f,
						posOffsetX + 20f, 0f,
						posOffsetX + 20f, 20f,
						posOffsetX, 20f,
					),
					uvs = Floats.values(
						u0 / pageW, v0 / pageH,
						u1 / pageW, v0 / pageH,
						u1 / pageW, v1 / pageH,
						u0 / pageW, v1 / pageH,
					),
					indices = Ints.values(0, 1, 2, 0, 2, 3),
				),
				offsets = null,
				page = 0,
			)

		// Pair 1: interior sub-patch whose UV edges (10.1, 19.9) bilinear-sample neighbor texels 9 and 20.
		// Pair 2: page-boundary sub-patch touching (0.0, 0.0) whose bilinear taps rely on CLAMP_TO_EDGE.
		val meshes = listOf(
			uvQuad("InteriorA", 0f, 10.1f, 10.1f, 19.9f, 19.9f),
			uvQuad("InteriorB", 100f, 10.1f, 10.1f, 19.9f, 19.9f),
			uvQuad("EdgeA", 0f, 0.0f, 0.0f, 8.0f, 8.0f),
			uvQuad("EdgeB", 100f, 0.0f, 0.0f, 8.0f, 8.0f),
		)
		val ir = RigIR(
			canvas = Canvas(256f, 256f),
			parameters = emptyList(),
			parts = listOf(Part("PartMain", "Main", meshes.map { ChildRef.MeshRef(it.id) })),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			meshes = meshes,
		).withDerivedRenderRoot()
		val pageIndexByDrawable = meshes.associate { it.id to 0 }

		val result = Cmo3AtlasUndedup.undeduplicate(ir, listOf(sourceAtlasPage), pageIndexByDrawable)
		assertEquals(setOf("InteriorB", "EdgeB"), result.duplicatedDrawableIds.toSet())
		assertTrue(result.pages.size >= 2, "Expected undeduplicated meshes to pack onto a new page")

		val decodedPages = result.pages.map { PngCodec.read(it.pngBytes) }

		fun sampleBilinearClamp(img: RasterImage, u: Float, v: Float): FloatArray {
			val fx = (u * img.width - 0.5f).coerceIn(0f, (img.width - 1).toFloat())
			val fy = (v * img.height - 0.5f).coerceIn(0f, (img.height - 1).toFloat())
			val x0 = fx.toInt()
			val y0 = fy.toInt()
			val x1 = (x0 + 1).coerceAtMost(img.width - 1)
			val y1 = (y0 + 1).coerceAtMost(img.height - 1)
			val wx = fx - x0
			val wy = fy - y0
			return FloatArray(4) { c ->
				val c00 = img.rgba[(y0 * img.width + x0) * 4 + c].toInt() and 0xFF
				val c10 = img.rgba[(y0 * img.width + x1) * 4 + c].toInt() and 0xFF
				val c01 = img.rgba[(y1 * img.width + x0) * 4 + c].toInt() and 0xFF
				val c11 = img.rgba[(y1 * img.width + x1) * 4 + c].toInt() and 0xFF
				val top = c00 * (1f - wx) + c10 * wx
				val bot = c01 * (1f - wx) + c11 * wx
				top * (1f - wy) + bot * wy
			}
		}

		val remappedById = result.ir.meshes.associateBy { it.id }
		for (dupId in listOf("InteriorB", "EdgeB")) {
			val origMesh = meshes.first { it.id == dupId }
			val remappedMesh = remappedById.getValue(dupId)
			val newPageIndex = result.pageIndexByDrawableId.getValue(dupId)
			assertTrue(newPageIndex > 0, "$dupId should be placed on a new page, got $newPageIndex")
			val newPage = decodedPages[newPageIndex]
			val origUvs = origMesh.geometry!!.uvs.shared()
			val newUvs = remappedMesh.geometry!!.uvs.shared()
			for (vIdx in 0 until origUvs.size / 2) {
				val expected = sampleBilinearClamp(sourcePage, origUvs[vIdx * 2], origUvs[vIdx * 2 + 1])
				val actual = sampleBilinearClamp(newPage, newUvs[vIdx * 2], newUvs[vIdx * 2 + 1])
				for (c in 0..3) {
					assertTrue(
						kotlin.math.abs(expected[c] - actual[c]) < 1e-2f,
						"$dupId corner $vIdx channel $c drifted: expected=${expected[c]} actual=${actual[c]}",
					)
				}
			}
		}
	}
}
