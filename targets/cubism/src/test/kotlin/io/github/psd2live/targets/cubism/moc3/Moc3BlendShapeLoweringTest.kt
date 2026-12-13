package io.github.psd2live.targets.cubism.moc3

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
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
}
