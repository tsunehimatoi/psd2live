package io.github.psd2live.targets.cubism.moc3

import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.IntensityModulator
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.Textures
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeKeyform
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeTarget
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Moc3BlendShapeLoweringTest {
	@Test
	fun reportsNoticeWhenBlendShapeIsBoundToNormalParameter() {
		val geometry =
			MeshGeometry(
				positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = Ints.values(0, 1, 2),
			)
		val normalBinding =
			BlendBinding(
				parameter = "ParamAngleZ",
				keys = Floats.values(-30f, 0f, 30f),
				neutralIndex = 1,
				shapes =
					listOf(
						MeshShape(Floats.values(1f, 0f, 1f, 0f, 1f, 0f), 500f, 1f, Rgb.White, Rgb.Black),
						null,
						MeshShape(Floats.values(-1f, 0f, -1f, 0f, -1f, 0f), 500f, 1f, Rgb.White, Rgb.Black),
					),
			)
		val blendBinding =
			BlendBinding(
				parameter = "ParamSmile",
				keys = Floats.values(0f, 1f),
				neutralIndex = 0,
				shapes =
					listOf(
						null,
						MeshShape(Floats.values(0f, 2f, 0f, 2f, 0f, 2f), 500f, 1f, Rgb.White, Rgb.Black),
					),
			)
		val model =
			RigIR(
				canvas = Canvas(100f, 100f),
				parameters =
					listOf(
						Parameter("ParamAngleZ", "Angle Z", -30f, 30f, 0f, blend = false),
						Parameter("ParamSmile", "Smile", 0f, 1f, 0f, blend = true),
					),
				parts = listOf(Part("PartNeck", "Neck", listOf(ChildRef.MeshRef("ArtMeshNeck")))),
				rootChildren = listOf(ChildRef.PartRef("PartNeck")),
				meshes =
					listOf(
						Mesh(
							id = "ArtMeshNeck",
							name = "Neck",
							parent = null,
							geometry = geometry,
							offsets = null,
							page = 0,
							shapes = listOf(normalBinding, blendBinding),
						),
					),
			)

		val lowered = Moc3Export.toMocDocument(model, MocVersion.V42)
		assertEquals(2, lowered.document.blendShapes.size)
		val notices = lowered.report.notices.filterIsInstance<ExportNotice.UnsupportedChange>()
		assertEquals(1, notices.size)
		assertTrue(
			notices.any {
				it.category == ExportEntityCategory.Drawable &&
					it.subject == "ArtMeshNeck" &&
					it.reason == ExportNoticeReason.BlendShapeOnNormalParameter("ParamAngleZ")
			},
			"Expected BlendShapeOnNormalParameter notice for ParamAngleZ, got: $notices",
		)
	}

	@Test
	fun roundTripsGlueBlendShapesAcrossMoc3V50AndCmo3() {
		val pMorph = Parameter("ParamGlueMorph", "Glue Morph", 0f, 1f, 0f, blend = true)
		val pGate = Parameter("ParamGlueGate", "Glue Gate", 0f, 1f, 1f, blend = false)
		val modulator =
			IntensityModulator(
				base = 1f,
				track = null,
				shapes =
					listOf(
						BlendBinding(
							parameter = "ParamGlueMorph",
							keys = Floats.values(0f, 1f),
							neutralIndex = 0,
							shapes = listOf(null, 0f),
							limits =
								listOf(
									BlendLimit(
										parameter = "ParamGlueGate",
										points = listOf(BlendLimitPoint(0f, 0f), BlendLimitPoint(1f, 1f)),
									),
								),
						),
					),
			)
		val meshA =
			Mesh(
				id = "ArtMeshA",
				name = "Mesh A",
				parent = null,
				geometry =
					MeshGeometry(
						positions = Floats.values(0f, 0f, 20f, 0f, 0f, 20f),
						uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
						indices = Ints.values(0, 1, 2),
					),
				offsets = null,
				page = 0,
				influences =
					listOf(
						DeformInfluence(
							source = InfluenceSource.DeformerChain(null),
							weights = Floats.values(0.5f, 0.5f, 0.5f),
							blendMode = InfluenceBlendMode.WEIGHTED_SUM,
							vertexIndices = Ints.values(0, 1, 2),
							intensity = 1f,
							intensityModulators = listOf(modulator),
							sourceRestPositions = Floats.values(40f, 0f, 60f, 0f, 40f, 20f),
							groupId = "SeamAB",
							order = 0,
						),
					),
			)
		val meshB =
			Mesh(
				id = "ArtMeshB",
				name = "Mesh B",
				parent = null,
				geometry =
					MeshGeometry(
						positions = Floats.values(40f, 0f, 60f, 0f, 40f, 20f),
						uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
						indices = Ints.values(0, 1, 2),
					),
				offsets = null,
				page = 0,
				influences =
					listOf(
						DeformInfluence(
							source = InfluenceSource.DeformerChain(null),
							weights = Floats.values(0.5f, 0.5f, 0.5f),
							blendMode = InfluenceBlendMode.WEIGHTED_SUM,
							vertexIndices = Ints.values(0, 1, 2),
							intensity = 1f,
							intensityModulators = listOf(modulator),
							sourceRestPositions = Floats.values(0f, 0f, 20f, 0f, 0f, 20f),
							groupId = "SeamAB",
							order = 0,
						),
					),
			)
		val ir =
			RigIR(
				canvas = Canvas(200f, 200f, originX = 100f, originY = 100f, pixelsPerUnit = 100f),
				parameters = listOf(pMorph, pGate),
				parts = listOf(Part("PartRoot", "Root", listOf(ChildRef.MeshRef("ArtMeshA"), ChildRef.MeshRef("ArtMeshB")))),
				rootChildren = listOf(ChildRef.PartRef("PartRoot")),
				meshes = listOf(meshA, meshB),
			)

		// 1. Write MOC3 v5.0 -> decode raw MocDocument -> verify GLUE blend-shape sections 149-151.
		val (mocBytes, mocReport) = Moc3Export.write(ir, MocVersion.V50)
		assertTrue(mocReport.notices.isEmpty(), "Unexpected MOC3 notices: ${mocReport.notices}")
		val decodedDoc = Moc3.read(mocBytes)
		val glueBlends = decodedDoc.blendShapes.filter { it.target == BlendShapeTarget.GLUE }
		assertEquals(1, glueBlends.size)
		assertEquals(0, glueBlends[0].targetIndex)
		assertEquals(1, glueBlends[0].limits.size)
		val deltas = glueBlends[0].keyforms.map { (it as BlendShapeKeyform.Glue).intensityDelta }
		assertEquals(2, deltas.size)
		assertTrue(abs(deltas[0] - 0f) < 1e-6f && abs(deltas[1] - (-1f)) < 1e-6f, "deltas=$deltas")

		// 2. MOC3 -> RigIR -> CMO3 fresh -> CMO3 import -> MOC3 v5.0 round-trip preserves glue blend shapes.
		val png = Bytes.wrap(PngCodec.write(RasterImage(16, 16, ByteArray(16 * 16 * 4) { 255.toByte() })))
		val importedFromMoc =
			Moc3Import.toIr(decodedDoc, RuntimeTarget.Cubism50).copy(
				textures = Textures(pages = listOf(TexturePage(16, 16, png)), bindings = mapOf("ArtMeshA" to 0, "ArtMeshB" to 0)),
			)
		var cmoBytes: ByteArray? = null
		Compiler.export(Cmo3Target(), importedFromMoc, ExportOptions("glue_bs")) { name, bytes ->
			if (name == "glue_bs.cmo3") cmoBytes = bytes
		}
		val importedFromCmo = Cmo3Import.fromModelSource(Cmo3.read(requireNotNull(cmoBytes)).root as CModelSource)
		val reimportedA = importedFromCmo.meshes.first { it.id == "ArtMeshA" }
		val mods = reimportedA.influences.flatMap { it.intensityModulators }
		assertEquals(1, mods.size)
		assertEquals(1, mods[0].shapes.size)
		assertEquals("ParamGlueMorph", mods[0].shapes[0].parameter)
		assertEquals(1, mods[0].shapes[0].limits.size)
		assertEquals(0f, mods[0].shapes[0].shapes[1])

		val (mocBytes2, _) = Moc3Export.write(importedFromCmo, MocVersion.V50)
		val glueBlends2 = Moc3.read(mocBytes2).blendShapes.filter { it.target == BlendShapeTarget.GLUE }
		assertEquals(1, glueBlends2.size)
		assertEquals(deltas, glueBlends2[0].keyforms.map { (it as BlendShapeKeyform.Glue).intensityDelta })
	}
}
