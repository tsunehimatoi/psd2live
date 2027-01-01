/**
 * Verifies Cubism MOC3 and CMO3 round-trip edge cases for blend shapes, seams, and deformers.
 */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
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
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.compat.CubismInfluenceCompat
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.internal.MeshOffsetsInterpolator
import io.github.psd2live.targets.cubism.lowering.CubismSeamLifter
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CubismRoundTripEdgeCaseTest {
	@Test
	fun v4MeshBlendShapeImportIgnoresDrawOrderDeltaWhileV5PreservesIt() {
		val geo = MeshGeometry(
			Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
			Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
			Ints.values(0, 1, 2),
		)
		val binding = BlendBinding(
			parameter = "ParamMorph",
			keys = Floats.values(0f, 1f),
			neutralIndex = 0,
			shapes = listOf(
				null,
				MeshShape(Floats.values(2f, 0f, 2f, 0f, 2f, 0f), drawOrder = 500f, opacity = 1f, Rgb.White, Rgb.Black),
			),
		)
		val baseIr = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("ParamMorph", "Morph", 0f, 1f, 0f, blend = true)),
			parts = listOf(Part("PartA", "A", listOf(ChildRef.MeshRef("MeshA")))),
			rootChildren = listOf(ChildRef.PartRef("PartA")),
			meshes = listOf(
				Mesh(
					id = "MeshA", name = "MeshA", parent = null, geometry = geo, offsets = null,
					drawOrder = 20f, opacity = 0.3f, page = 0, shapes = listOf(binding),
				),
			),
		)

		val v4Doc = Moc3.read(Moc3.write(Moc3Export.toMocDocument(baseIr, MocVersion.V42).document))
		val v4Imported = Moc3Import.toIr(v4Doc)
		val v4Shape = v4Imported.meshes.single().shapes.single().shapes[1]!!
		assertEquals(20f, v4Shape.drawOrder, 1e-4f, "MOC3 v4 should ignore ArtMesh blend-shape drawOrder deltas")
		assertEquals(0.3f, v4Shape.opacity, 1e-4f, "MOC3 v4 should ignore ArtMesh blend-shape opacity deltas")

		val v5Doc = Moc3.read(Moc3.write(Moc3Export.toMocDocument(baseIr, MocVersion.V50).document))
		val v5Imported = Moc3Import.toIr(v5Doc)
		val v5Shape = v5Imported.meshes.single().shapes.single().shapes[1]!!
		assertEquals(500f, v5Shape.drawOrder, 1e-4f, "MOC3 v5 should preserve ArtMesh blend-shape drawOrder deltas")
		assertEquals(1f, v5Shape.opacity, 1e-4f, "MOC3 v5 should preserve ArtMesh blend-shape opacity deltas")
	}

	@Test
	fun keyformBundlePreservesSubEpsilonAndDuplicateGeometryKeys() {
		// Case 1: sub-EPS_KEY step keys (1.999999f, 2.0f) in geometry with matching opacity channel.
		val tightKeys = floatArrayOf(-1f, 0.5f, 1.999999f, 2f, 5f)
		val geoGrid = KeyGrid(
			listOf(KeyAxis("P", Floats.wrap(tightKeys))),
			tightKeys.indices.map { i -> KeyCell(Ints.values(i), MeshOffsets(Floats.values(i.toFloat(), 0f))) },
		)
		val opGrid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("P", Floats.values(-1f, 1.999999f, 2f, 5f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(1f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(1f)),
				KeyCell(Ints.values(2), ChannelValue.Scalar(0f)),
				KeyCell(Ints.values(3), ChannelValue.Scalar(0f)),
			),
		)
		val tightRes = buildKeyformBundle(
			geometryGrid = geoGrid,
			geometryBlend = MeshOffsetsInterpolator,
			channels = mapOf(Channel.OPACITY to opGrid),
			statics = mapOf(Channel.OPACITY to ChannelValue.Scalar(1f)),
			requireGeometry = false,
			outOfSpanPolicy = OutOfSpanPolicy.RejectOwner,
		)
		val tightBundle = assertIs<KeyformBundleResult.Bundled>(tightRes).bundle
		assertEquals(5, tightBundle.axes.single().keys.size)
		assertEquals(1f, (tightBundle.cells[2].channels[Channel.OPACITY] as ChannelValue.Scalar).value)
		assertEquals(0f, (tightBundle.cells[3].channels[Channel.OPACITY] as ChannelValue.Scalar).value)

		// Case 2: duplicate adjacent keys (-0.67f, -0.67f) in geometry with deduplicated channel axis.
		val dupKeys = floatArrayOf(-1f, -0.67f, -0.67f, 1f)
		val dupGeo = KeyGrid(
			listOf(KeyAxis("P", Floats.wrap(dupKeys))),
			dupKeys.indices.map { i -> KeyCell(Ints.values(i), MeshOffsets(Floats.values(i.toFloat(), 0f))) },
		)
		val dupOp = KeyGrid<ChannelValue>(
			listOf(KeyAxis("P", Floats.values(-1f, -0.67f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(0f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(0.5f)),
				KeyCell(Ints.values(2), ChannelValue.Scalar(1f)),
			),
		)
		val dupRes = buildKeyformBundle(
			geometryGrid = dupGeo,
			geometryBlend = MeshOffsetsInterpolator,
			channels = mapOf(Channel.OPACITY to dupOp),
			statics = mapOf(Channel.OPACITY to ChannelValue.Scalar(1f)),
			requireGeometry = false,
			outOfSpanPolicy = OutOfSpanPolicy.RejectOwner,
		)
		val dupBundle = assertIs<KeyformBundleResult.Bundled>(dupRes).bundle
		assertEquals(4, dupBundle.axes.single().keys.size)
		assertEquals(0.5f, (dupBundle.cells[1].channels[Channel.OPACITY] as ChannelValue.Scalar).value)
		assertEquals(0.5f, (dupBundle.cells[2].channels[Channel.OPACITY] as ChannelValue.Scalar).value)
	}

	@Test
	fun influenceCompatRecoversIndirectChainedDynamicSeamWithoutProxies() {
		fun triMesh(id: String, parent: String, x0: Float): Mesh = Mesh(
			id = id,
			name = id,
			parent = parent,
			geometry = MeshGeometry(
				Floats.values(x0, 0f, x0 + 10f, 0f, x0, 10f),
				Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				Ints.values(0, 1, 2),
			),
			offsets = null,
			page = 0,
		)
		val dynTrack = KeyGrid<ChannelValue>(
			listOf(KeyAxis("ParamBlend", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(1f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(0f)),
			),
		)
		val baseMeshes = listOf(
			triMesh("M0", "D0", 0f),
			triMesh("M1", "D1", 20f),
			triMesh("M2", "D2", 40f),
			triMesh("M3", "D3", 60f),
		)
		// Chain:
		//  0: M0 <-> M1 (static, vertex 0)
		//  1: M3 <-> M2 (static, vertex 1 of M2 gets weight 1.0 -> 100% replaced by M3[1])
		//  2: M2 <-> M0 (dynamic on ParamBlend, touches both M2[0] (unmodified) and M2[1] (100% M3[1])!)
		val seams = listOf(
			CubismSeamRecord("S0", "M0", "M1", listOf(CubismSeamPair(0, 0, 0.5f, 0.5f)), emptyMap(), 1f),
			CubismSeamRecord("S1", "M3", "M2", listOf(CubismSeamPair(1, 1, 0f, 1f)), emptyMap(), 1f),
			CubismSeamRecord(
				"S2", "M2", "M0",
				listOf(CubismSeamPair(0, 0, 0.5f, 0.5f), CubismSeamPair(1, 1, 0f, 1f)),
				mapOf(Channel.GLUE_INTENSITY to dynTrack),
				1f,
			),
		)
		val liftedMeshes = CubismSeamLifter.lift(baseMeshes, seams)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(Parameter("ParamBlend", "Blend", 0f, 1f, 0f)),
			deformers = (0..3).map { i ->
				Deformer.Rotation("D$i", "D$i", parent = null, part = null, baseAngle = 0f, pivot = KeyGrid.single(Pivot(0f, 0f, 0f, 1f)))
			},
			parts = listOf(Part("P0", "P0", liftedMeshes.map { ChildRef.MeshRef(it.id) })),
			rootChildren = listOf(ChildRef.PartRef("P0")),
			meshes = liftedMeshes,
		)

		val notices = ArrayList<ExportNotice>()
		val lowered = CubismInfluenceCompat().lower(ir, RuntimeTarget.Cubism50, notices)
		assertEquals(4, lowered.ir.meshes.size, "Expected zero proxy meshes for chained dynamic seam reconstruction")
		assertEquals(3, lowered.seams.size, "Expected all 3 original seams to reconstruct cleanly")
		assertTrue(lowered.ir.meshes.all { it.influences.isEmpty() })
		val s2 = lowered.seams.last()
		assertEquals("S2", s2.id)
		assertEquals(2, s2.pairs.size, "Both direct (0,0) and indirect (1,1) pairs must be recovered")
	}

	@Test
	fun artMeshKeyformOpacitiesPreserveUnclampedSynthesizedCornersAcrossMoc3AndCmo3() {
		val geo = MeshGeometry(
			Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
			Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
			Ints.values(0, 1, 2),
		)
		val axes = listOf(
			KeyAxis("ParamA", Floats.values(0f, 1f)),
			KeyAxis("ParamB", Floats.values(0f, 1f)),
		)
		val rawOpacities = listOf(1.00005f, 0.5f, 0.5f, -0.5f)
		val opacityGrid = KeyGrid<ChannelValue>(
			axes,
			listOf(
				KeyCell(Ints.values(0, 0), ChannelValue.Scalar(rawOpacities[0])),
				KeyCell(Ints.values(1, 0), ChannelValue.Scalar(rawOpacities[1])),
				KeyCell(Ints.values(0, 1), ChannelValue.Scalar(rawOpacities[2])),
				KeyCell(Ints.values(1, 1), ChannelValue.Scalar(rawOpacities[3])),
			),
		)
		val mesh = Mesh(
			id = "CornerMesh",
			name = "CornerMesh",
			parent = null,
			geometry = geo,
			offsets = null,
			channels = mapOf(Channel.OPACITY to opacityGrid),
			page = 0,
		)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(
				Parameter("ParamA", "A", 0f, 1f, 0f),
				Parameter("ParamB", "B", 0f, 1f, 0f),
			),
			parts = listOf(Part("Part0", "Part0", listOf(ChildRef.MeshRef("CornerMesh")))),
			rootChildren = listOf(ChildRef.PartRef("Part0")),
			meshes = listOf(mesh),
		)

		// 1. MOC3 round-trip preserves negative and >1 corner opacities verbatim.
		val mocDoc = Moc3Export.toMocDocument(ir).document
		val mocBytes = Moc3.write(mocDoc)
		val rereadMoc = Moc3.read(mocBytes)
		val mocOps = rereadMoc.artMeshes.single().keyforms.map { it.opacity }
		for (i in rawOpacities.indices) {
			assertEquals(rawOpacities[i], mocOps[i], 1e-6f, "MOC3 corner $i opacity should stay unclamped")
		}

		// 2. CMO3 round-trip preserves negative and >1 corner opacities verbatim.
		val png1x1 = PngCodec.write(RasterImage(1, 1, byteArrayOf(-1, -1, -1, -1)))
		val cmo = Cmo3Conversion.freshCmo3(
			ir = ir,
			pages = listOf(Cmo3Conversion.AtlasPage(png1x1, 1, 1)),
			pageIndexByDrawableId = mapOf("CornerMesh" to 0),
			modelName = "Synthetic",
			nowMillis = 0L,
			obfuscateKey = 0,
		)
		val reimported = Cmo3Import.toIr(cmo.model.root as io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource)
		val cmoOps = reimported.meshes.single().channels[Channel.OPACITY]!!.cells.map { (it.form as ChannelValue.Scalar).value }
		for (i in rawOpacities.indices) {
			assertEquals(rawOpacities[i], cmoOps[i], 1e-6f, "CMO3 corner $i opacity should stay unclamped")
		}
	}
}
