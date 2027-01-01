/**
 * Verifies MOC3 v6 offscreen composite and seam compatibility lowering and round-tripping.
 */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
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
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.Textures
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.lowering.CubismSeamLifter
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.moc3.Moc3ExportOptions
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.moc.MocCodec
import io.github.psd2live.targets.cubism.moc3.format.moc.MocSections
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.format.moc.Section
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Moc3V6OffscreenAndSeamCompatTest {
	private fun quadMesh(
		id: String,
		parent: String?,
		x0: Float = 0f,
		y0: Float = 0f,
		size: Float = 100f,
		offsets: KeyGrid<MeshOffsets>? = null,
		shapes: List<BlendBinding<MeshShape>> = emptyList(),
		influences: List<DeformInfluence> = emptyList(),
		visible: Boolean = true,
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
		shapes = shapes,
		drawOrder = drawOrder,
		opacity = opacity,
		visible = visible,
		page = 0,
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
			axes = listOf(KeyAxis(paramId, Floats.wrap(floatArrayOf(minVal, 0f, maxVal)))),
			cells = listOf(
				KeyCell(Ints.wrap(intArrayOf(0)), Pivot(ox, oy, minVal, 1f)),
				KeyCell(Ints.wrap(intArrayOf(1)), Pivot(ox, oy, 0f, 1f)),
				KeyCell(Ints.wrap(intArrayOf(2)), Pivot(ox, oy, maxVal, 1f)),
			),
		),
	)

	private fun intensityTrack(paramId: String, v0: Float = 0f, v1: Float = 1f): KeyGrid<ChannelValue> = KeyGrid(
		axes = listOf(KeyAxis(paramId, Floats.wrap(floatArrayOf(0f, 1f)))),
		cells = listOf(
			KeyCell(Ints.wrap(intArrayOf(0)), ChannelValue.Scalar(v0)),
			KeyCell(Ints.wrap(intArrayOf(1)), ChannelValue.Scalar(v1)),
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
	fun moc3V6WithZeroOffscreensEmitsPerPartOffscreenTablesFilledWithMinusOne() {
		val ir = RigIR(
			canvas = Canvas(256f, 256f, 128f, -128f, 256f),
			parameters = listOf(Parameter("ParamA", "ParamA", -1f, 1f, 0f)),
			parts = listOf(
				Part("PartA", "PartA", listOf(ChildRef.MeshRef("MeshA"))),
				Part("PartB", "PartB", listOf(ChildRef.MeshRef("MeshB"))),
				Part("PartEmpty", "PartEmpty", emptyList()),
			),
			rootChildren = listOf(ChildRef.PartRef("PartA"), ChildRef.PartRef("PartB"), ChildRef.PartRef("PartEmpty")),
			meshes = listOf(quadMesh("MeshA", null), quadMesh("MeshB", null, x0 = 50f)),
		).withDerivedRenderRoot()

		val (mocBytesV6, _) = Moc3Export.write(ir, MocVersion.V53)
		val containerV6 = MocCodec.read(mocBytesV6)
		val sectionsV6 = MocSections(containerV6)

		assertTrue(sectionsV6.isPresent(Section.OFFSCREEN_BY_PART), "v6 must emit OFFSCREEN_BY_PART even with 0 offscreens")
		assertTrue(sectionsV6.isPresent(Section.OFFSCREEN_BY_PART_ALIAS), "v6 must emit OFFSCREEN_BY_PART_ALIAS even with 0 offscreens")
		assertContentEquals(intArrayOf(-1, -1, -1), sectionsV6.intArray(Section.OFFSCREEN_BY_PART))
		assertContentEquals(intArrayOf(-1, -1, -1), sectionsV6.intArray(Section.OFFSCREEN_BY_PART_ALIAS))

		val decodedV6 = Moc3.read(mocBytesV6)
		assertEquals(MocVersion.V53, decodedV6.version)
		assertTrue(decodedV6.offscreens.isEmpty())
		assertEquals(3, decodedV6.parts.size)

		// Earlier versions must not emit v6 offscreen tables.
		val (mocBytesV5, _) = Moc3Export.write(ir, MocVersion.V50)
		val sectionsV5 = MocSections(MocCodec.read(mocBytesV5))
		assertFalse(sectionsV5.isPresent(Section.OFFSCREEN_BY_PART))
		assertFalse(sectionsV5.isPresent(Section.OFFSCREEN_BY_PART_ALIAS))
	}

	@Test
	fun moc3V6MultiKeyformOffscreenMapsPerPartKeyformInSection160() {
		val pA = Parameter("ParamA", "ParamA", 0f, 1f, 0f)
		val opGrid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("ParamA", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(0f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(1f)),
			),
		)
		val ir = RigIR(
			canvas = Canvas(256f, 256f, 128f, -128f, 256f),
			parameters = listOf(pA),
			parts = listOf(
				Part(
					id = "PartIsoAnim",
					name = "PartIsoAnim",
					children = listOf(ChildRef.MeshRef("MeshA")),
					groupMode = GroupMode.ISOLATED,
					channels = mapOf(Channel.OPACITY to opGrid),
					composite = Composite(opacity = 1f),
				),
				Part(
					id = "PartPlain",
					name = "PartPlain",
					children = listOf(ChildRef.MeshRef("MeshB")),
				),
				Part(
					id = "PartIsoStatic",
					name = "PartIsoStatic",
					children = listOf(ChildRef.MeshRef("MeshC")),
					groupMode = GroupMode.ISOLATED,
					composite = Composite(opacity = 0.5f),
				),
			),
			rootChildren = listOf(
				ChildRef.PartRef("PartIsoAnim"),
				ChildRef.PartRef("PartPlain"),
				ChildRef.PartRef("PartIsoStatic"),
			),
			meshes = listOf(
				quadMesh("MeshA", null),
				quadMesh("MeshB", null, x0 = 50f),
				quadMesh("MeshC", null, x0 = 100f),
			),
		).withDerivedRenderRoot()

		val (mocBytes, _) = Moc3Export.write(ir, MocVersion.V53)
		val sections = MocSections(MocCodec.read(mocBytes))
		// Section 152 is per-part (3 entries: offscreen 0, none, offscreen 1).
		assertContentEquals(intArrayOf(0, -1, 1), sections.intArray(Section.OFFSCREEN_BY_PART))
		// Section 160 is per-part-keyform (4 entries: PartIsoAnim has 2 forms [0, 1], PartPlain has 1 [-1], PartIsoStatic has 1 [2]).
		assertContentEquals(intArrayOf(0, 1, -1, 2), sections.intArray(Section.OFFSCREEN_BY_PART_ALIAS))
	}

	@Test
	fun omittedHiddenOrGuidePartnerEmitsHiddenProxyInsteadOfDroppingSeam() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 0f, oy = 0f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 80f, oy = 30f)
		val meshA = quadMesh("MeshVisible", "RotA")
		val meshBHidden = quadMesh("MeshHidden", "RotB", visible = false)

		val seam = CubismSeamRecord(
			id = "GlueVisHid",
			meshA = "MeshVisible",
			meshB = "MeshHidden",
			pairs = listOf(CubismSeamPair(0, 0, 0.8f, 0.2f), CubismSeamPair(1, 1, 0.6f, 0.4f)),
		)
		val baseIr = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(
				Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshVisible"), ChildRef.MeshRef("MeshHidden"))),
			),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB),
			meshes = listOf(meshA, meshBHidden),
			textures = Textures(pages = listOf(TexturePage(8, 8, Bytes.wrap(byteArrayOf(1, 2, 3, 4))))),
		).withDerivedRenderRoot()
		val liftedIr = baseIr.copy(meshes = CubismSeamLifter.lift(baseIr.meshes, listOf(seam)))

		// 1. Moc3Export with exportHiddenDrawables = false
		val exported = Moc3Export.toMocDocument(
			liftedIr,
			MocVersion.V50,
			options = Moc3ExportOptions(exportHiddenDrawables = false),
		)
		assertTrue(
			exported.report.notices.none { it is ExportNotice.UnsupportedChange && it.reason == ExportNoticeReason.GlueNamesAnUnknownDrawable },
			"Seam must not be dropped when partner is omitted: ${exported.report.notices}",
		)
		assertTrue(
			exported.report.notices.any {
				it is ExportNotice.UnsupportedChange &&
					it.subject == "MeshHidden" &&
					it.reason == ExportNoticeReason.HiddenDrawableOmittedByExportOption
			},
			"Omitted hidden mesh must still be reported",
		)
		assertEquals(1, exported.document.glues.size, "Visible mesh must keep its seam via a hidden proxy")
		assertTrue(exported.document.artMeshes.none { it.id == "MeshHidden" })
		assertTrue(exported.document.artMeshes.any { it.id.startsWith("__p2l_proxy_") })

		val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(exported.document)), RuntimeTarget.Cubism50)
		for (pose in listOf(
			emptyMap(),
			mapOf("ParamA" to 25f, "ParamB" to -20f),
			mapOf("ParamA" to -30f, "ParamB" to 30f),
		)) {
			val expected = IrDeformationEvaluator.evaluate(liftedIr, pose).worldPositions.getValue("MeshVisible")
			val actual = IrDeformationEvaluator.evaluate(reimported, pose).worldPositions.getValue("MeshVisible")
			assertTrue(maxVertexError(expected, actual) < 1e-2f, "Visible mesh diverged at $pose: ${maxVertexError(expected, actual)}")
		}

		// 2. Moc3Target.bundle with a guide/sketch partner part (guide_parts defaults to false)
		val guideIr = baseIr.copy(
			parts = listOf(
				Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshVisible"))),
				Part("PartGuide", "Guide", listOf(ChildRef.MeshRef("MeshHidden")), sketch = true),
			),
			rootChildren = listOf(ChildRef.PartRef("PartMain"), ChildRef.PartRef("PartGuide")),
			meshes = CubismSeamLifter.lift(listOf(meshA, meshBHidden.copy(visible = true)), listOf(seam)),
		).withDerivedRenderRoot()
		val bundle = Moc3Target.bundle(guideIr, ExportOptions(baseName = "model"))
		assertTrue(
			bundle.report.notices.none { it is ExportNotice.UnsupportedChange && it.reason == ExportNoticeReason.GlueNamesAnUnknownDrawable },
			"Moc3Target.bundle must not drop seam to omitted guide partner: ${bundle.report.notices}",
		)
		val bundleMocBytes = bundle.files.single { it.name.endsWith(".moc3") }.bytes
		val bundleDoc = Moc3.read(bundleMocBytes)
		assertEquals(1, bundleDoc.glues.size)
		val bundleReimported = Moc3Import.toIr(bundleDoc, RuntimeTarget.Cubism50)
		val pose = mapOf("ParamA" to 20f, "ParamB" to -25f)
		val expectedGuide = IrDeformationEvaluator.evaluate(guideIr, pose).worldPositions.getValue("MeshVisible")
		val actualGuide = IrDeformationEvaluator.evaluate(bundleReimported, pose).worldPositions.getValue("MeshVisible")
		assertTrue(maxVertexError(expectedGuide, actualGuide) < 1e-2f)
	}

	@Test
	fun coincidentVerticesDisambiguateByLocalOffsetsAndBlendShapes() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -1f, 1f, 0f),
			Parameter("ParamB", "ParamB", -1f, 1f, 0f),
			Parameter("ParamBlend", "ParamBlend", 0f, 1f, 0f, blend = true),
		)
		// MeshA and MeshB both have TWO coincident vertices at (0.25, 0.25) (vertices 0 and 1),
		// with completely opposite keyform offsets and BlendShape deltas!
		val coincidentPos = Floats.wrap(
			floatArrayOf(
				0.25f, 0.25f, // v0: coincident with v1!
				0.25f, 0.25f, // v1: coincident with v0!
				0.75f, 0.25f,
				0.50f, 0.75f,
			),
		)
		val uvs = Floats.wrap(floatArrayOf(0f, 0f, 0f, 0f, 1f, 0f, 0.5f, 1f))
		val indices = Ints.wrap(intArrayOf(0, 2, 3, 1, 2, 3))

		val offsetsA = KeyGrid(
			axes = listOf(KeyAxis("ParamA", Floats.values(-1f, 0f, 1f))),
			cells = listOf(
				KeyCell(Ints.values(0), MeshOffsets(Floats.values(-20f, 0f, 30f, 15f, 0f, 0f, 0f, 0f))),
				KeyCell(Ints.values(1), MeshOffsets(Floats.wrap(FloatArray(8)))),
				KeyCell(Ints.values(2), MeshOffsets(Floats.values(20f, 0f, -30f, -15f, 0f, 0f, 0f, 0f))),
			),
		)
		val offsetsB = KeyGrid(
			axes = listOf(KeyAxis("ParamB", Floats.values(-1f, 0f, 1f))),
			cells = listOf(
				KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, -25f, -15f, 40f, 0f, 0f, 0f, 0f))),
				KeyCell(Ints.values(1), MeshOffsets(Floats.wrap(FloatArray(8)))),
				KeyCell(Ints.values(2), MeshOffsets(Floats.values(0f, 25f, 15f, -40f, 0f, 0f, 0f, 0f))),
			),
		)
		val shapeB = BlendBinding(
			parameter = "ParamBlend",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(
				null,
				MeshShape(Floats.values(12f, -4f, -18f, 9f, 0f, 0f, 0f, 0f), 500f, 1f, Rgb.White, Rgb.Black),
			),
		)
		val meshA = Mesh(
			id = "MeshA",
			name = "MeshA",
			parent = null,
			geometry = MeshGeometry(coincidentPos, uvs, indices),
			offsets = offsetsA,
			page = 0,
		)
		val meshB = Mesh(
			id = "MeshB",
			name = "MeshB",
			parent = null,
			geometry = MeshGeometry(coincidentPos, uvs, indices),
			offsets = offsetsB,
			shapes = listOf(shapeB),
			page = 0,
		)

		// Pair v0 <-> v1 and v1 <-> v0 (crossed coincident pairing!) to ensure rest-position order alone would fail!
		val seam = CubismSeamRecord(
			id = "GlueCoincident",
			meshA = "MeshA",
			meshB = "MeshB",
			pairs = listOf(
				CubismSeamPair(vertexA = 0, vertexB = 1, weightA = 0.7f, weightB = 0.3f),
				CubismSeamPair(vertexA = 1, vertexB = 0, weightA = 0.4f, weightB = 0.6f),
			),
		)
		val baseIr = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA"), ChildRef.MeshRef("MeshB")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			meshes = listOf(meshA, meshB),
		).withDerivedRenderRoot()
		val liftedIr = baseIr.copy(meshes = CubismSeamLifter.lift(baseIr.meshes, listOf(seam)))

		val doc = Moc3Export.toMocDocument(liftedIr, MocVersion.V50).document
		assertEquals(1, doc.glues.size, "Coincident reciprocal seam must pair cleanly without proxies")
		assertEquals(2, doc.artMeshes.size)

		val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(doc)), RuntimeTarget.Cubism50)
		for (pose in listOf(
			mapOf("ParamA" to 1f, "ParamB" to 1f, "ParamBlend" to 1f),
			mapOf("ParamA" to -1f, "ParamB" to 0.5f, "ParamBlend" to 0.7f),
			mapOf("ParamA" to 0.5f, "ParamB" to -1f, "ParamBlend" to 0f),
		)) {
			for (id in listOf("MeshA", "MeshB")) {
				val expected = IrDeformationEvaluator.evaluate(liftedIr, pose).worldPositions.getValue(id)
				val actual = IrDeformationEvaluator.evaluate(reimported, pose).worldPositions.getValue(id)
				assertTrue(
					maxVertexError(expected, actual) < 1e-2f,
					"Coincident vertex swap detected on $id at $pose: err=${maxVertexError(expected, actual)}",
				)
			}
		}
	}

	@Test
	fun chainedMultiDynamicAndMixedSeamsReconstructLosslesslyWithoutBakeFallback() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
			Parameter("ParamC", "ParamC", -30f, 30f, 0f),
			Parameter("ParamI0", "ParamI0", 0f, 1f, 1f),
			Parameter("ParamI1", "ParamI1", 0f, 1f, 1f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 0f, oy = 0f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 60f, oy = 10f)
		val rotC = rotationDeformer("RotC", "ParamC", ox = 120f, oy = -20f)
		val meshA = quadMesh("MeshA", "RotA")
		val meshB = quadMesh("MeshB", "RotB")
		val meshC = quadMesh("MeshC", "RotC")

		val track0 = intensityTrack("ParamI0", 0.1f, 1f)
		val track1 = intensityTrack("ParamI1", 0.2f, 0.9f)

		val cases = listOf(
			// 1. Two distinct dynamic intensity channels in a chain (intensityChannels.size == 2 cross-terms)
			"multi-dynamic" to listOf(
				CubismSeamRecord("G0", "MeshA", "MeshB", listOf(CubismSeamPair(0, 0, 0.6f, 0.5f)), mapOf(Channel.GLUE_INTENSITY to track0)),
				CubismSeamRecord("G1", "MeshB", "MeshC", listOf(CubismSeamPair(0, 0, 0.4f, 0.7f)), mapOf(Channel.GLUE_INTENSITY to track1)),
			),
			// 2. Shared identical dynamic track across two chained seams (degree-2 in same channel)
			"shared-dynamic" to listOf(
				CubismSeamRecord("G0", "MeshA", "MeshB", listOf(CubismSeamPair(0, 0, 0.5f, 0.6f)), mapOf(Channel.GLUE_INTENSITY to track0)),
				CubismSeamRecord("G1", "MeshB", "MeshC", listOf(CubismSeamPair(0, 0, 0.4f, 0.5f)), mapOf(Channel.GLUE_INTENSITY to track0)),
			),
			// 3. Static then dynamic (produces negative dynamic weight on MeshB)
			"static-then-dynamic" to listOf(
				CubismSeamRecord("G0", "MeshA", "MeshB", listOf(CubismSeamPair(0, 0, 0.5f, 0.5f))),
				CubismSeamRecord("G1", "MeshB", "MeshC", listOf(CubismSeamPair(0, 0, 0.6f, 0.4f)), mapOf(Channel.GLUE_INTENSITY to track1)),
			),
			// 4. Dynamic then static (produces overlapping +w/-w dynamic terms on MeshC)
			"dynamic-then-static" to listOf(
				CubismSeamRecord("G0", "MeshA", "MeshB", listOf(CubismSeamPair(0, 0, 0.6f, 0.4f)), mapOf(Channel.GLUE_INTENSITY to track0)),
				CubismSeamRecord("G1", "MeshB", "MeshC", listOf(CubismSeamPair(0, 0, 0.5f, 0.5f))),
			),
			// 5. Static chain with complementary 0.5/0.5 weights (singular 2x2 matrix)
			"static-singular" to listOf(
				CubismSeamRecord("G0", "MeshA", "MeshB", listOf(CubismSeamPair(0, 0, 0.5f, 0.5f))),
				CubismSeamRecord("G1", "MeshB", "MeshC", listOf(CubismSeamPair(0, 0, 0.5f, 0.5f))),
			),
		)

		val testPoses = listOf(
			mapOf("ParamA" to 25f, "ParamB" to -20f, "ParamC" to 15f, "ParamI0" to 1f, "ParamI1" to 1f),
			mapOf("ParamA" to -30f, "ParamB" to 30f, "ParamC" to -25f, "ParamI0" to 0.5f, "ParamI1" to 0.25f),
			mapOf("ParamA" to 15f, "ParamB" to 20f, "ParamC" to -30f, "ParamI0" to 0f, "ParamI1" to 1f),
			mapOf("ParamA" to -10f, "ParamB" to -25f, "ParamC" to 30f, "ParamI0" to 1f, "ParamI1" to 0f),
		)

		for ((label, chainSeams) in cases) {
			val baseIr = RigIR(
				canvas = Canvas(512f, 512f, 256f, -256f, 512f),
				parameters = params,
				parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA"), ChildRef.MeshRef("MeshB"), ChildRef.MeshRef("MeshC")))),
				rootChildren = listOf(ChildRef.PartRef("PartMain")),
				deformers = listOf(rotA, rotB, rotC),
				meshes = listOf(meshA, meshB, meshC),
			).withDerivedRenderRoot()
			val liftedIr = baseIr.copy(meshes = CubismSeamLifter.lift(baseIr.meshes, chainSeams))

			val doc = Moc3Export.toMocDocument(liftedIr, MocVersion.V50).document
			assertEquals(2, doc.glues.size, "[$label] must reconstruct exact 2 chained glues")
			assertEquals(3, doc.artMeshes.size, "[$label] must reconstruct without proxy meshes or bake fallback")
			assertTrue(doc.glues.all { g -> g.pairs.any { it.weightB > 0f } }, "[$label] must preserve weightB on chained seams")

			val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(doc)), RuntimeTarget.Cubism50)
			for (pose in testPoses) {
				for (id in listOf("MeshA", "MeshB", "MeshC")) {
					val expected = IrDeformationEvaluator.evaluate(liftedIr, pose).worldPositions.getValue(id)
					val actual = IrDeformationEvaluator.evaluate(reimported, pose).worldPositions.getValue(id)
					assertTrue(
						maxVertexError(expected, actual) < 1e-2f,
						"[$label] diverged on $id at $pose: err=${maxVertexError(expected, actual)}",
					)
				}
			}
		}
	}

	@Test
	fun chainedMultiDynamicWithOmittedEndpointUsesChainedHiddenProxy() {
		val params = listOf(
			Parameter("ParamA", "ParamA", -30f, 30f, 0f),
			Parameter("ParamB", "ParamB", -30f, 30f, 0f),
			Parameter("ParamC", "ParamC", -30f, 30f, 0f),
			Parameter("ParamI0", "ParamI0", 0f, 1f, 1f),
			Parameter("ParamI1", "ParamI1", 0f, 1f, 1f),
		)
		val rotA = rotationDeformer("RotA", "ParamA", ox = 0f, oy = 0f)
		val rotB = rotationDeformer("RotB", "ParamB", ox = 60f, oy = 10f)
		val rotC = rotationDeformer("RotC", "ParamC", ox = 120f, oy = -20f)
		val meshA = quadMesh("MeshA", "RotA", visible = false)
		val meshB = quadMesh("MeshB", "RotB")
		val meshC = quadMesh("MeshC", "RotC")

		val g0 = CubismSeamRecord("G0", "MeshA", "MeshB", listOf(CubismSeamPair(0, 0, 0.5f, 0.6f)), mapOf(Channel.GLUE_INTENSITY to intensityTrack("ParamI0")))
		val g1 = CubismSeamRecord("G1", "MeshB", "MeshC", listOf(CubismSeamPair(0, 0, 0.4f, 0.7f)), mapOf(Channel.GLUE_INTENSITY to intensityTrack("ParamI1")))

		val baseIr = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA"), ChildRef.MeshRef("MeshB"), ChildRef.MeshRef("MeshC")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			deformers = listOf(rotA, rotB, rotC),
			meshes = listOf(meshA, meshB, meshC),
		).withDerivedRenderRoot()
		val liftedIr = baseIr.copy(meshes = CubismSeamLifter.lift(baseIr.meshes, listOf(g0, g1)))

		val exported = Moc3Export.toMocDocument(
			liftedIr,
			MocVersion.V50,
			options = Moc3ExportOptions(exportHiddenDrawables = false),
		)
		assertEquals(2, exported.document.glues.size, "Must emit chained proxy seam + B<->C seam")
		val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(exported.document)), RuntimeTarget.Cubism50)
		for (pose in listOf(
			mapOf("ParamA" to 25f, "ParamB" to -20f, "ParamC" to 15f, "ParamI0" to 0.8f, "ParamI1" to 0.6f),
			mapOf("ParamA" to -30f, "ParamB" to 20f, "ParamC" to -25f, "ParamI0" to 0.3f, "ParamI1" to 1f),
		)) {
			for (id in listOf("MeshB", "MeshC")) {
				val expected = IrDeformationEvaluator.evaluate(liftedIr, pose).worldPositions.getValue(id)
				val actual = IrDeformationEvaluator.evaluate(reimported, pose).worldPositions.getValue(id)
				assertTrue(
					maxVertexError(expected, actual) < 1e-2f,
					"Chained omitted-endpoint proxy diverged on $id at $pose: err=${maxVertexError(expected, actual)}",
				)
			}
		}
	}

	@Test
	fun hiddenProxyBlendShapesZeroOutOpacityAndDrawOrder() {
		val params = listOf(
			Parameter("ParamBlend", "ParamBlend", 0f, 1f, 0f, blend = true),
		)
		val localShapeBinding = BlendBinding(
			parameter = "ParamBlend",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(
				null,
				MeshShape(
					deltas = Floats.values(20f, -10f, 5f, 15f),
					drawOrder = 750f,
					opacity = 1f,
					multiply = Rgb(0.5f, 0.25f, 0.75f),
					screen = Rgb(0.2f, 0.3f, 0.4f),
				),
			),
		)
		val meshA = quadMesh(
			id = "MeshA",
			parent = null,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain(null),
					weights = Floats.values(0.5f, 0.5f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.values(0, 1),
					sourceRestPositions = Floats.values(0f, 0f, 100f, 0f),
					localShapes = listOf(localShapeBinding),
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(512f, 512f, 256f, -256f, 512f),
			parameters = params,
			parts = listOf(Part("PartMain", "Main", listOf(ChildRef.MeshRef("MeshA")))),
			rootChildren = listOf(ChildRef.PartRef("PartMain")),
			meshes = listOf(meshA),
		).withDerivedRenderRoot()

		val doc = Moc3Export.toMocDocument(ir, MocVersion.V50).document
		val proxy = doc.artMeshes.single { it.id.startsWith("__p2l_proxy_") }
		assertEquals(0f, proxy.keyforms.first().opacity, 1e-6f)
		assertEquals(0f, proxy.keyforms.first().drawOrder, 1e-6f)

		val reimported = Moc3Import.toIr(Moc3.read(Moc3.write(doc)), RuntimeTarget.Cubism50)
		val eval = IrDeformationEvaluator.evaluate(reimported, mapOf("ParamBlend" to 1f))
		assertEquals(0f, eval.opacity.getValue(proxy.id), 1e-5f, "Proxy opacity must remain 0 under BlendShape activation")
		assertEquals(0f, eval.drawOrder.getValue(proxy.id), 1e-5f, "Proxy drawOrder must remain 0 under BlendShape activation")

		val expectedA = IrDeformationEvaluator.evaluate(ir, mapOf("ParamBlend" to 1f)).worldPositions.getValue("MeshA")
		val actualA = eval.worldPositions.getValue("MeshA")
		assertTrue(maxVertexError(expectedA, actualA) < 1e-2f, "Visible mesh deformation via proxy BlendShape must remain exact")
	}
}
