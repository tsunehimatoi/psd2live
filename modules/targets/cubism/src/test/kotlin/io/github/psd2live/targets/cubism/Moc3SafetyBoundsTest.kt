/**
 * Verifies MOC3 safety bounds for 16-bit indices and mixed parameter type encoding.
 */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.*
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.MocDocument
import io.github.psd2live.targets.cubism.moc3.format.moc.CanvasInfo
import io.github.psd2live.targets.cubism.moc3.format.moc.MocParameter
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.format.moc.ParameterType
import io.github.psd2live.targets.cubism.moc3.format.model.Glue
import io.github.psd2live.targets.cubism.moc3.format.model.GlueVertexPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Moc3SafetyBoundsTest {
	@Test fun moc3RejectsTriangleIndexExceeding16BitLimit() {
		val mesh = Mesh(
			id = "ArtMeshOverflow",
			name = "Overflow",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = Ints.values(0, 1, 70_000),
			),
			offsets = null,
			page = 0,
		)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			meshes = listOf(mesh),
			textures = Textures(pages = listOf(TexturePage(64, 64, Bytes.of(byteArrayOf())))),
		)
		val failure = assertFailsWith<IllegalArgumentException> {
			Moc3Export.toMocDocument(ir)
		}
		assertTrue(failure.message.orEmpty().contains("16-bit limit"), "Unexpected message: ${failure.message}")
	}

	@Test fun moc3RejectsGlueVertexIndexExceeding16BitLimit() {
		val doc = MocDocument(
			version = MocVersion.V42,
			canvas = CanvasInfo(100f, 0f, 0f, 100f, 100f),
			parameters = emptyList(),
			keyformBindings = emptyMap(),
			parts = emptyList(),
			deformers = emptyList(),
			artMeshes = emptyList(),
			glues = listOf(
				Glue(
					id = "GlueOverflow",
					meshAIndex = 0,
					meshBIndex = 1,
					keyformBindingIndex = -1,
					pairs = listOf(GlueVertexPair(vertexA = 0, vertexB = 70_000, weightA = 0.5f, weightB = 0.5f)),
					intensityKeyforms = floatArrayOf(1f),
				),
			),
			renderOrderGroups = emptyList(),
		)
		val failure = assertFailsWith<IllegalArgumentException> {
			Moc3.write(doc)
		}
		assertTrue(failure.message.orEmpty().contains("16-bit limit"), "Unexpected message: ${failure.message}")
	}

	@Test fun moc3EncodesMixedNullAndNonNullParameterTypesWithoutNpe() {
		val doc = MocDocument(
			version = MocVersion.V42,
			canvas = CanvasInfo(100f, 0f, 0f, 100f, 100f),
			parameters = listOf(
				MocParameter(
					id = "ParamNormalNull",
					minimumValue = -1f,
					maximumValue = 1f,
					defaultValue = 0f,
					type = null,
					repeats = false,
				),
				MocParameter(
					id = "ParamBlend",
					minimumValue = 0f,
					maximumValue = 1f,
					defaultValue = 0f,
					type = ParameterType.BLEND_SHAPE,
					repeats = false,
				),
			),
			keyformBindings = emptyMap(),
			parts = emptyList(),
			deformers = emptyList(),
			artMeshes = emptyList(),
			glues = emptyList(),
			renderOrderGroups = emptyList(),
		)
		val bytes = Moc3.write(doc)
		val decoded = Moc3.read(bytes)
		assertEquals(ParameterType.NORMAL, decoded.parameters[0].type)
		assertEquals(ParameterType.BLEND_SHAPE, decoded.parameters[1].type)
	}
}
