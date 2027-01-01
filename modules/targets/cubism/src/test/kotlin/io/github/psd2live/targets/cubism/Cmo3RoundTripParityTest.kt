/** Verifies CMO3 round-trip parity for step-switch keyforms, visibility flags, canvas PPU, and origin. */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.cubism.cmo3.Cmo3Export
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Cmo3RoundTripParityTest {
	@TempDir lateinit var temp: Path

	private fun blankPngBytes(size: Int = 16): Bytes {
		val rgba = ByteArray(size * size * 4) { 255.toByte() }
		return Bytes.wrap(PngCodec.write(RasterImage(size, size, rgba)))
	}

	private fun exportCmo3Bytes(ir: RigIR, baseName: String = "parity"): ByteArray {
		Compiler.export(Cmo3Target(), ir, ExportOptions(baseName)) { name, bytes ->
			Files.write(temp.resolve(name), bytes)
		}
		return Files.readAllBytes(temp.resolve("$baseName.cmo3"))
	}

	private fun triangleGeometry(): MeshGeometry =
		MeshGeometry(
			positions = Floats.wrap(floatArrayOf(0f, 0f, 16f, 0f, 0f, 16f)),
			uvs = Floats.wrap(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)),
			indices = Ints.wrap(intArrayOf(0, 1, 2)),
		)

	@Test
	fun tightStepSwitchKeyformsSurviveCmo3RoundTrip() {
		val png = blankPngBytes()
		val toggleKeys = floatArrayOf(0f, 1.499f, 1.5f, 3f)
		val zeroDeltas = Floats.wrap(FloatArray(6))
		val shiftedDeltas = Floats.wrap(floatArrayOf(2f, 0f, 2f, 0f, 2f, 0f))

		val ir = RigIR(
			canvas = Canvas(width = 128f, height = 128f, originX = 64f, originY = -64f),
			authoring = Authoring(runtime = "Cubism53"),
			parameters = listOf(Parameter("ParamToggle", "Toggle", 0f, 3f, 0f)),
			parts = listOf(
				Part(
					id = "Part0",
					name = "Part0",
					children = listOf(ChildRef.MeshRef("MeshStepBoth"), ChildRef.MeshRef("MeshStepChannelOnly")),
				),
			),
			meshes = listOf(
				Mesh(
					id = "MeshStepBoth",
					name = "Mesh Step Both",
					parent = null,
					geometry = triangleGeometry(),
					offsets = KeyGrid(
						axes = listOf(KeyAxis("ParamToggle", Floats.wrap(toggleKeys))),
						cells = listOf(
							KeyCell(Ints.wrap(intArrayOf(0)), MeshOffsets(zeroDeltas)),
							KeyCell(Ints.wrap(intArrayOf(1)), MeshOffsets(zeroDeltas)),
							KeyCell(Ints.wrap(intArrayOf(2)), MeshOffsets(shiftedDeltas)),
							KeyCell(Ints.wrap(intArrayOf(3)), MeshOffsets(shiftedDeltas)),
						),
					),
					channels = mapOf(
						Channel.OPACITY to KeyGrid(
							axes = listOf(KeyAxis("ParamToggle", Floats.wrap(toggleKeys))),
							cells = listOf(
								KeyCell(Ints.wrap(intArrayOf(0)), ChannelValue.Scalar(0f)),
								KeyCell(Ints.wrap(intArrayOf(1)), ChannelValue.Scalar(0f)),
								KeyCell(Ints.wrap(intArrayOf(2)), ChannelValue.Scalar(1f)),
								KeyCell(Ints.wrap(intArrayOf(3)), ChannelValue.Scalar(1f)),
							),
						),
					),
					page = 0,
				),
				Mesh(
					id = "MeshStepChannelOnly",
					name = "Mesh Step Channel Only",
					parent = null,
					geometry = triangleGeometry(),
					offsets = KeyGrid(
						axes = listOf(KeyAxis("ParamToggle", Floats.wrap(floatArrayOf(0f, 3f)))),
						cells = listOf(
							KeyCell(Ints.wrap(intArrayOf(0)), MeshOffsets(zeroDeltas)),
							KeyCell(Ints.wrap(intArrayOf(1)), MeshOffsets(shiftedDeltas)),
						),
					),
					channels = mapOf(
						Channel.OPACITY to KeyGrid(
							axes = listOf(KeyAxis("ParamToggle", Floats.wrap(toggleKeys))),
							cells = listOf(
								KeyCell(Ints.wrap(intArrayOf(0)), ChannelValue.Scalar(0f)),
								KeyCell(Ints.wrap(intArrayOf(1)), ChannelValue.Scalar(0f)),
								KeyCell(Ints.wrap(intArrayOf(2)), ChannelValue.Scalar(1f)),
								KeyCell(Ints.wrap(intArrayOf(3)), ChannelValue.Scalar(1f)),
							),
						),
					),
					page = 0,
				),
			),
			textures = Textures(
				pages = listOf(TexturePage(16, 16, png)),
				bindings = mapOf("MeshStepBoth" to 0, "MeshStepChannelOnly" to 0),
			),
		)

		val reimported = Cmo3Import.fromModelSource(Cmo3.read(exportCmo3Bytes(ir, "step_keys")).root as CModelSource)

		for (meshId in listOf("MeshStepBoth", "MeshStepChannelOnly")) {
			val mesh = reimported.meshes.single { it.id == meshId }
			val opacityGrid = assertNotNull(mesh.channels[Channel.OPACITY], "$meshId opacity channel should survive")
			val axis = opacityGrid.axes.single()
			assertEquals("ParamToggle", axis.parameter)
			assertContentEquals(toggleKeys, axis.keys.shared())
			val byCoord = opacityGrid.cells.associate { it.coordinate[0] to (it.form as ChannelValue.Scalar).value }
			assertEquals(0f, byCoord[0])
			assertEquals(0f, byCoord[1])
			assertEquals(1f, byCoord[2])
			assertEquals(1f, byCoord[3])
		}
	}

	@Test
	fun hiddenPartAndDeformerVisibilityRoundTripsThroughCmo3() {
		val png = blankPngBytes()
		val unitLattice = KeyGrid.single(LatticePoints(Floats.wrap(floatArrayOf(0f, 0f, 16f, 0f, 0f, 16f, 16f, 16f))))
		val unitPivot = KeyGrid.single(Pivot(8f, 8f, 0f, 1f))
		val ir = RigIR(
			canvas = Canvas(width = 128f, height = 128f, originX = 64f, originY = -64f),
			authoring = Authoring(runtime = "Cubism53"),
			parameters = emptyList(),
			parts = listOf(
				Part(id = "PartVisible", name = "Visible Part", children = listOf(ChildRef.MeshRef("Mesh0")), visible = true),
				Part(id = "PartHidden", name = "Hidden Part", children = emptyList(), visible = false),
			),
			rootChildren = listOf(ChildRef.PartRef("PartVisible"), ChildRef.PartRef("PartHidden")),
			deformers = listOf(
				Deformer.Warp(
					id = "WarpHidden",
					name = "Hidden Warp",
					parent = null,
					part = "PartVisible",
					rows = 1,
					columns = 1,
					bilinear = true,
					lattice = unitLattice,
					visible = false,
				),
				Deformer.Rotation(
					id = "RotHidden",
					name = "Hidden Rotation",
					parent = null,
					part = "PartVisible",
					baseAngle = 0f,
					pivot = unitPivot,
					visible = false,
				),
				Deformer.Rotation(
					id = "RotVisible",
					name = "Visible Rotation",
					parent = null,
					part = "PartVisible",
					baseAngle = 0f,
					pivot = unitPivot,
					visible = true,
				),
			),
			meshes = listOf(
				Mesh(
					id = "Mesh0",
					name = "Mesh0",
					parent = null,
					geometry = triangleGeometry(),
					offsets = null,
					page = 0,
				),
			),
			textures = Textures(
				pages = listOf(TexturePage(16, 16, png)),
				bindings = mapOf("Mesh0" to 0),
			),
		)

		val cmo3Bytes = exportCmo3Bytes(ir, "visibility")
		val model = Cmo3.read(cmo3Bytes)
		val reimported = Cmo3Import.fromModelSource(model.root as CModelSource)

		assertTrue(reimported.parts.single { it.id == "PartVisible" }.visible)
		assertFalse(reimported.parts.single { it.id == "PartHidden" }.visible)
		assertFalse(reimported.deformers.single { it.id == "WarpHidden" }.visible)
		assertFalse(reimported.deformers.single { it.id == "RotHidden" }.visible)
		assertTrue(reimported.deformers.single { it.id == "RotVisible" }.visible)

		// Toggling visibility on an existing retained CMO3 also persists.
		val edited = reimported.copy(
			deformers = reimported.deformers.map { d ->
				if (d.id == "RotVisible" && d is Deformer.Rotation) d.copy(visible = false) else d
			},
		)
		Cmo3Export.apply(edited, model)
		val afterEdit = Cmo3Import.fromModelSource(Cmo3.read(Cmo3.write(model)).root as CModelSource)
		assertFalse(afterEdit.deformers.single { it.id == "RotVisible" }.visible)
	}

	@Test
	fun canvasPixelsPerUnitAndOriginRoundTripThroughCmo3() {
		val png = blankPngBytes()
		fun makeIr(width: Float, height: Float, originX: Float, originY: Float, ppu: Float?): RigIR = RigIR(
			canvas = Canvas(width = width, height = height, originX = originX, originY = originY, pixelsPerUnit = ppu),
			authoring = Authoring(runtime = "Cubism53"),
			parameters = emptyList(),
			parts = listOf(Part(id = "Part0", name = "Part0", children = listOf(ChildRef.MeshRef("Mesh0")))),
			meshes = listOf(Mesh(id = "Mesh0", name = "Mesh0", parent = null, geometry = triangleGeometry(), offsets = null, page = 0)),
			textures = Textures(pages = listOf(TexturePage(16, 16, png)), bindings = mapOf("Mesh0" to 0)),
		)

		// Explicit PPU=1 and custom origin.
		val ppu1 = makeIr(width = 1680f, height = 1680f, originX = 900f, originY = -1100f, ppu = 1f)
		val reimported1 = Cmo3Import.fromModelSource(Cmo3.read(exportCmo3Bytes(ppu1, "ppu1")).root as CModelSource)
		assertEquals(1f, reimported1.canvas.pixelsPerUnit)
		assertEquals(1f, Moc3Export.mocPixelsPerUnitFor(reimported1))
		assertEquals(900f, reimported1.canvas.originX)
		assertEquals(-1100f, reimported1.canvas.originY)

		// Explicit PPU=100 and centered origin.
		val ppu100 = makeIr(width = 2000f, height = 2000f, originX = 1000f, originY = -1000f, ppu = 100f)
		val reimported100 = Cmo3Import.fromModelSource(Cmo3.read(exportCmo3Bytes(ppu100, "ppu100")).root as CModelSource)
		assertEquals(100f, reimported100.canvas.pixelsPerUnit)
		assertEquals(100f, Moc3Export.mocPixelsPerUnitFor(reimported100))
		assertEquals(1000f, reimported100.canvas.originX)
		assertEquals(-1000f, reimported100.canvas.originY)

		// Null PPU defaults to canvas width in CMO3 skeleton so MOC3 bake scale stays unchanged.
		val ppuDefault = makeIr(width = 1024f, height = 1024f, originX = 512f, originY = -512f, ppu = null)
		val reimportedDefault = Cmo3Import.fromModelSource(Cmo3.read(exportCmo3Bytes(ppuDefault, "ppu_default")).root as CModelSource)
		assertEquals(1024f, reimportedDefault.canvas.pixelsPerUnit)
		assertEquals(1024f, Moc3Export.mocPixelsPerUnitFor(reimportedDefault))
	}
}
