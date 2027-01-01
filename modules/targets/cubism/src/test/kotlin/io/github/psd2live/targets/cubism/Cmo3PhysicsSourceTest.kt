/** Verifies CMO3 physics export round-trips X/Y/angle sources and skips missing or blank parameters. */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.*
import io.github.psd2live.targets.cubism.cmo3.format.model.type.GVector2
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class Cmo3PhysicsSourceTest {
	@TempDir lateinit var temp: Path

	@Test
	fun cmo3PhysicsRoundTripsVerticalSourceInputsAndOutputs() {
		val rgba = ByteArray(16 * 16 * 4) { 255.toByte() }
		val png = Bytes.wrap(PngCodec.write(RasterImage(16, 16, rgba)))
		val ir = RigIR(
			canvas = Canvas(width = 64f, height = 64f),
			authoring = Authoring(runtime = "Cubism53"),
			parameters = listOf(
				Parameter("ParamInX", "In X", -30f, 30f, 0f),
				Parameter("ParamInY", "In Y", -30f, 30f, 0f),
				Parameter("ParamInA", "In A", -30f, 30f, 0f),
				Parameter("ParamOutX", "Out X", -1f, 1f, 0f),
				Parameter("ParamOutY", "Out Y", -1f, 1f, 0f),
				Parameter("ParamOutA", "Out A", -1f, 1f, 0f),
			),
			parts = listOf(Part(id = "Part0", name = "Part0", children = listOf(ChildRef.MeshRef("Mesh0")), drawOrder = 500)),
			meshes = listOf(
				Mesh(
					id = "Mesh0",
					name = "Mesh0",
					parent = null,
					geometry = MeshGeometry(
						positions = Floats.wrap(floatArrayOf(0f, 0f, 16f, 0f, 8f, 16f)),
						uvs = Floats.wrap(floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f)),
						indices = Ints.wrap(intArrayOf(0, 1, 2)),
					),
					offsets = null,
					drawOrder = 500f,
					page = 0,
				),
			),
			textures = Textures(pages = listOf(TexturePage(16, 16, png)), bindings = mapOf("Mesh0" to 0)),
			physics = Physics(
				groups = listOf(
					PhysicsGroup(
						id = "PhysXYZ",
						name = "Phys XYZ",
						inputs = listOf(
							PhysicsInput("ParamInX", 50f, PhysicsSource.X, false),
							PhysicsInput("ParamInY", 75f, PhysicsSource.Y, true),
							PhysicsInput("ParamInA", 100f, PhysicsSource.ANGLE, false),
						),
						outputs = listOf(
							PhysicsOutput("ParamOutX", 1, 2f, 80f, PhysicsSource.X, false),
							PhysicsOutput("ParamOutY", 1, 3.5f, 90f, PhysicsSource.Y, true),
							PhysicsOutput("ParamOutA", 1, 4f, 100f, PhysicsSource.ANGLE, false),
						),
						segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
						normalization = PhysicsNormalization(-10f, 0f, 10f, -10f, 0f, 10f),
					),
				),
				fps = 60f,
			),
		)

		Compiler.export(Cmo3Target(), ir, ExportOptions("physics_y")) { name, bytes ->
			Files.write(temp.resolve(name), bytes)
		}
		val root = Cmo3.read(Files.readAllBytes(temp.resolve("physics_y.cmo3"))).root as CModelSource
		val physSet = assertNotNull(root.physicsSettingsSourceSet as? CPhysicsSettingsSourceSet)
		val setting = Cmo3Import.elementsOf(physSet._sourceCubismPhysics).filterIsInstance<CPhysicsSettingsSource>().single()

		val inputs = Cmo3Import.elementsOf(setting.inputs).filterIsInstance<CPhysicsInput>()
		assertEquals(3, inputs.size)
		assertEquals(
			listOf(CPhysicsSourceType.SRC_TO_X, CPhysicsSourceType.SRC_TO_Y, CPhysicsSourceType.SRC_TO_G_ANGLE),
			inputs.map { it.type },
		)
		assertEquals(listOf(false, true, false), inputs.map { it.isReverse })

		val outputs = Cmo3Import.elementsOf(setting.outputs).filterIsInstance<CPhysicsOutput>()
		assertEquals(3, outputs.size)
		assertEquals(
			listOf(CPhysicsSourceType.SRC_TO_X, CPhysicsSourceType.SRC_TO_Y, CPhysicsSourceType.SRC_TO_G_ANGLE),
			outputs.map { it.type },
		)
		val scaleX = assertNotNull(outputs[0].translationScale as? GVector2)
		assertEquals(2f, scaleX.x)
		assertEquals(0f, scaleX.y)
		assertEquals(0f, outputs[0].angleScale)

		val scaleY = assertNotNull(outputs[1].translationScale as? GVector2)
		assertEquals(0f, scaleY.x)
		assertEquals(3.5f, scaleY.y)
		assertEquals(0f, outputs[1].angleScale)
		assertEquals(true, outputs[1].isReverse)

		val scaleA = assertNotNull(outputs[2].translationScale as? GVector2)
		assertEquals(0f, scaleA.x)
		assertEquals(0f, scaleA.y)
		assertEquals(4f, outputs[2].angleScale)
	}

	@Test
	fun cmo3PhysicsSkipsMissingAndBlankInputOrOutputParametersGracefully() {
		val rgba = ByteArray(16 * 16 * 4) { 255.toByte() }
		val png = Bytes.wrap(PngCodec.write(RasterImage(16, 16, rgba)))
		val ir = RigIR(
			canvas = Canvas(width = 64f, height = 64f),
			authoring = Authoring(runtime = "Cubism53"),
			parameters = listOf(
				Parameter("ParamIn", "In", -30f, 30f, 0f),
				Parameter("ParamOut", "Out", -1f, 1f, 0f),
			),
			parts = listOf(Part(id = "Part0", name = "Part0", children = listOf(ChildRef.MeshRef("Mesh0")), drawOrder = 500)),
			meshes = listOf(
				Mesh(
					id = "Mesh0",
					name = "Mesh0",
					parent = null,
					geometry = MeshGeometry(
						positions = Floats.wrap(floatArrayOf(0f, 0f, 16f, 0f, 8f, 16f)),
						uvs = Floats.wrap(floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f)),
						indices = Ints.wrap(intArrayOf(0, 1, 2)),
					),
					offsets = null,
					drawOrder = 500f,
					page = 0,
				),
			),
			textures = Textures(pages = listOf(TexturePage(16, 16, png)), bindings = mapOf("Mesh0" to 0)),
			physics = Physics(
				groups = listOf(
					PhysicsGroup(
						id = "PhysPartial",
						name = "Phys Partial",
						inputs = listOf(
							PhysicsInput("ParamIn", 50f, PhysicsSource.X, false),
							PhysicsInput("ParamMissingIn", 40f, PhysicsSource.ANGLE, false),
							PhysicsInput("", 20f, PhysicsSource.Y, false),
						),
						outputs = listOf(
							PhysicsOutput("ParamMissingOut", 1, 2f, 80f, PhysicsSource.ANGLE, false),
							PhysicsOutput("", 1, 1f, 50f, PhysicsSource.X, false),
							PhysicsOutput("ParamOut", 1, 3f, 90f, PhysicsSource.ANGLE, true),
						),
						segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
						normalization = PhysicsNormalization(-10f, 0f, 10f, -10f, 0f, 10f),
					),
				),
				fps = 60f,
			),
		)

		Compiler.export(Cmo3Target(), ir, ExportOptions("physics_missing")) { name, bytes ->
			Files.write(temp.resolve(name), bytes)
		}
		val root = Cmo3.read(Files.readAllBytes(temp.resolve("physics_missing.cmo3"))).root as CModelSource
		val physSet = assertNotNull(root.physicsSettingsSourceSet as? CPhysicsSettingsSourceSet)
		val setting = Cmo3Import.elementsOf(physSet._sourceCubismPhysics).filterIsInstance<CPhysicsSettingsSource>().single()

		val inputs = Cmo3Import.elementsOf(setting.inputs).filterIsInstance<CPhysicsInput>()
		assertEquals(1, inputs.size)
		assertEquals(CPhysicsSourceType.SRC_TO_X, inputs[0].type)

		val outputs = Cmo3Import.elementsOf(setting.outputs).filterIsInstance<CPhysicsOutput>()
		assertEquals(1, outputs.size)
		assertEquals(CPhysicsSourceType.SRC_TO_G_ANGLE, outputs[0].type)
		assertEquals(3f, outputs[0].angleScale)
		assertEquals(true, outputs[0].isReverse)
	}
}
