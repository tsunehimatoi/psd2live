package io.github.psd2live.targets.cubism

import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.restMeshesToCanvasSpace
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.cubism.cmo3.Cmo3AtlasUndedup
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.Cmo3Export
import io.github.psd2live.targets.cubism.cmo3.Cmo3GraphIndex
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Model
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CControllerExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CControllerPoint
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInputExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_TextureAtlasRegion
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine
import io.github.psd2live.targets.cubism.cmo3.format.model.type.GVector2
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import java.util.Random
import kotlin.math.abs
import kotlin.math.ulp
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A .cmo3 keeps the base of a mesh on the canvas, in pixels, and its forms in the space of the parent deformer,
 * 0..1 under a warp. A float near 4500 steps by 0.0005, so a form taken relative to those pixels is off by up
 * to 0.8 px under a warp 3200 px high.
 */
class Cmo3MeshSpaceTest {
	private val random = Random(20_260_102)

	private fun around(center: Float, spread: Float) = center + (random.nextFloat() * 2f - 1f) * spread

	private fun points(centerX: Float, centerY: Float, spreadX: Float, spreadY: Float) =
		FloatArray(VERTICES * 2) { if (it % 2 == 0) around(centerX, spreadX) else around(centerY, spreadY) }

	private fun mesh(id: String, parent: String?, rest: FloatArray, spreadX: Float, spreadY: Float): Mesh {
		fun offsets() = Floats.wrap(points(0f, 0f, spreadX, spreadY))
		val xs = rest.filterIndexed { i, _ -> i % 2 == 0 }; val ys = rest.filterIndexed { i, _ -> i % 2 == 1 }
		return Mesh(
			id = id, name = id, parent = parent,
			geometry = MeshGeometry(
				Floats.wrap(rest),
				Floats.wrap(FloatArray(rest.size) { i ->
					if (i % 2 == 0) (rest[i] - xs.min()) / (xs.max() - xs.min()) else (rest[i] - ys.min()) / (ys.max() - ys.min())
				}),
				Ints.wrap(IntArray((VERTICES - 2) * 3) { it / 3 + it % 3 }),
			),
			// ParamY rests at 0.3, between its keys: the nearest one, 0, is the default key.
			offsets = KeyGrid(
				listOf(KeyAxis("ParamX", Floats.values(-30f, 0f, 30f)), KeyAxis("ParamY", Floats.values(0f, 1f))),
				(0 until 6).map { cell ->
					val at = intArrayOf(cell % 3, cell / 3)
					KeyCell(Ints.wrap(at), MeshOffsets(if (at[0] == 1 && at[1] == 0) Floats.wrap(FloatArray(rest.size)) else offsets()))
				},
			),
			shapes = listOf(BlendBinding("ParamSmile", Floats.values(0f, 1f), 0, listOf(null, MeshShape(offsets(), 500f, 1f, Rgb.White, Rgb.Black)))),
			page = 0,
		)
	}

	/** The warp spans (500, 1300)..(3500, 4500) and the rotation sits at (2000, 3000), both straight. */
	private fun rig(paths: List<DeformPath> = emptyList()): RigIR {
		val meshes = listOf(
			mesh("UnderWarp", "Body", points(0.5f, 0.95f, 0.03f, 0.03f), 0.02f, 0.02f),
			mesh("UnderRotation", "Head", points(300f, -700f, 120f, 120f), 40f, 40f),
			mesh("OnCanvas", null, points(1500f, 4400f, 200f, 200f), 60f, 60f),
		)
		return RigIR(
			canvas = Canvas(5000f, 6000f),
			authoring = Authoring(runtime = "Cubism53", paths = paths),
			parameters = listOf(
				Parameter("ParamX", "X", -30f, 30f, 0f),
				Parameter("ParamY", "Y", 0f, 1f, 0.3f),
				Parameter("ParamSmile", "Smile", 0f, 1f, 0f, blend = true),
			),
			parts = listOf(Part(id = "Part0", name = "Part0", children = meshes.map { ChildRef.MeshRef(it.id) })),
			deformers = listOf(
				Deformer.Warp("Body", "Body", null, "Part0", rows = 2, columns = 2, bilinear = true, lattice = KeyGrid.single(
					LatticePoints(Floats.wrap(FloatArray(18) { i -> if (i % 2 == 0) 500f + 1500f * (i / 2 % 3) else 1300f + 1600f * (i / 2 / 3) })),
				)),
				Deformer.Rotation("Head", "Head", null, "Part0", baseAngle = 0f, pivot = KeyGrid.single(Pivot(2000f, 3000f, 0f, 1f))),
			),
			meshes = meshes,
			textures = Textures(
				pages = listOf(TexturePage(16, 16, Bytes.wrap(PngCodec.write(RasterImage(16, 16, ByteArray(16 * 16 * 4) { -1 }))))),
				bindings = meshes.associate { it.id to 0 },
			),
		)
	}

	private fun model(ir: RigIR): Cmo3Model = Cmo3Target().convert(ir, ExportOptions("space")).model

	private val Cmo3Model.source get() = root as CModelSource

	private val Cmo3Model.drawables get() = Cmo3GraphIndex(source).drawableByIdStr

	private val CArtMeshSource.forms get() = Cmo3Import.elementsOf(keyforms).filterIsInstance<CArtMeshForm>()

	private val CArtMeshSource.base get() = positions as FloatArray

	private val CArtMeshForm.points get() = positions as FloatArray

	/** Where every key and blend shape of the mesh puts its vertices, in the parent's space. */
	private fun Mesh.keyedPoints(): List<FloatArray> {
		val rest = geometry!!.positions.shared()
		val deltas = offsets!!.cells.map { it.form.deltas } + shapes.flatMap { it.shapes }.filterNotNull().map { it.deltas }
		return deltas.map { d -> FloatArray(rest.size) { rest[it] + d[it] } }
	}

	/** One of [found] for each of [expected], every coordinate as exact as a float of its size can hold it. */
	private fun assertSamePoints(expected: List<FloatArray>, found: List<FloatArray>, what: String) {
		assertEquals(expected.size, found.size, "$what: number of forms")
		for ((index, points) in expected.withIndex()) {
			val farthest = found.minOf { other -> points.indices.maxOf { abs(points[it] - other[it]) - 2 * abs(points[it]).ulp } }
			assertTrue(farthest <= 1e-6f, "$what: form $index is off by $farthest")
		}
	}

	private fun Mesh.key(x: Int, y: Int): FloatArray =
		keyedPoints()[offsets!!.cells.indexOfFirst { it.coordinate.shared().contentEquals(intArrayOf(x, y)) }]

	/** The default pose on the canvas: ParamX on its key 0, ParamY at 0.3 between its two. */
	private fun Mesh.onCanvas(): FloatArray {
		val low = key(1, 0); val high = key(1, 1)
		return FloatArray(low.size) { i ->
			val local = 0.7f * low[i] + 0.3f * high[i]
			when (id) {
				"UnderWarp" -> if (i % 2 == 0) 500f + 3000f * local else 1300f + 3200f * local
				"UnderRotation" -> if (i % 2 == 0) 2000f + local else 3000f + local
				else -> local
			}
		}
	}

	/** A file as Cubism Editor writes it: the base in canvas pixels, each form with all the digits of its own space. */
	private fun editorFile(): Cmo3Model = model(rig()).also { model ->
		for ((id, source) in model.drawables) for (form in source.forms) {
			val step = if (id == "UnderWarp") 1e-4f else 1e-2f
			form.positions = FloatArray(form.points.size) { around(form.points[it], step) }
		}
	}

	@Test fun anImportedMeshRestsInTheSpaceOfItsParentWithEveryKeyAsTheFileHasIt() {
		val file = editorFile()
		val imported = Cmo3Import.fromModelSource(file.source)
		for ((id, source) in file.drawables) {
			val mesh = imported.meshes.single { it.id == id }
			assertSamePoints(source.forms.map { it.points }, mesh.keyedPoints(), id)
			val defaultKey = mesh.offsets!!.cells.single { it.coordinate.shared().contentEquals(intArrayOf(1, 0)) }
			assertTrue(defaultKey.form.deltas.shared().all { it == 0f }, "$id rests at its default key")
		}
		assertTrue(imported.meshes.single { it.id == "UnderWarp" }.geometry!!.positions.shared().all { it in 0f..1f })
	}

	@Test fun anImportedMeshMovesBetweenKeysAsTheFileSays() {
		val file = editorFile()
		val imported = Cmo3Import.fromModelSource(file.source)
		val pose = mapOf("ParamX" to 11f, "ParamY" to 0.7f)
		val moved = IrDeformationEvaluator.evaluate(imported, pose).worldPositions.getValue("UnderWarp")
		val mesh = imported.meshes.single { it.id == "UnderWarp" }
		val forms = file.drawables.getValue("UnderWarp").forms.map { it.points }
		fun form(x: Int, y: Int) = mesh.key(x, y).let { key -> forms.minBy { points -> points.indices.maxOf { abs(points[it] - key[it]) } } }
		val corners = listOf(form(1, 0) to (19.0 / 30) * 0.3, form(2, 0) to (11.0 / 30) * 0.3, form(1, 1) to (19.0 / 30) * 0.7, form(2, 1) to (11.0 / 30) * 0.7)
		val farthest = moved.indices.maxOf { i ->
			val local = corners.sumOf { (points, weight) -> points[i].toDouble() * weight }
			abs(moved[i] - if (i % 2 == 0) 500 + 3000 * local else -(1300 + 3200 * local))
		}
		assertTrue(farthest <= 0.01, "off by $farthest px")
	}

	private val open = points(0.5f, 0.5f, 0.03f, 0.03f)
	private val closed = FloatArray(open.size) { i -> if (i % 2 == 0) open[i] else 0.5f }

	/** A mouth that is closed, so flat, at the default pose, while the base shows its art as it was drawn, open. */
	private fun mouth(rest: FloatArray): RigIR = rig().let { ir ->
		val mesh = mesh("UnderWarp", "Body", open, 0.02f, 0.02f).let { it.copy(geometry = it.geometry!!.copy(positions = Floats.wrap(rest)), shapes = emptyList(), offsets = KeyGrid(
			listOf(KeyAxis("ParamX", Floats.values(-30f, 0f, 30f)), KeyAxis("ParamOpen", Floats.values(0f, 1f))),
			(0 until 6).map { cell ->
				val shape = if (cell / 3 == 0) closed else open
				KeyCell(Ints.values(cell % 3, cell / 3), MeshOffsets(Floats.wrap(FloatArray(open.size) { i -> shape[i] - rest[i] + if (i % 2 == 0) 0.05f * (cell % 3 - 1) else 0f })))
			},
		)) }
		ir.copy(parameters = ir.parameters + Parameter("ParamOpen", "Open", 0f, 1f, 0f), meshes = listOf(mesh), restPose = mapOf("ParamOpen" to 1f))
	}

	@Test fun aMeshThatIsFlatByDefaultRestsAtTheKeyThatShowsItsArt() {
		val file = model(mouth(rest = open))
		val mouth = Cmo3Import.fromModelSource(file.source).meshes.single()
		assertContentEquals(open, mouth.geometry!!.positions.shared())
		assertSamePoints(file.drawables.getValue("UnderWarp").forms.map { it.points }, mouth.keyedPoints(), "mouth")
	}

	/** Points of the warp's 0..1 on the canvas. */
	private fun inWarp(local: FloatArray) = FloatArray(local.size) { i -> if (i % 2 == 0) 500f + 3000f * local[i] else 1300f + 3200f * local[i] }

	/** A .cmo3 with one mesh of these [keys] by ParamX -30, 0, 30 and ParamY 0, 1, whose [base] shows its art on the canvas. */
	private fun fileOf(keys: List<FloatArray>, base: FloatArray): Cmo3Model {
		val rest = keys[1]
		val grid = KeyGrid(
			listOf(KeyAxis("ParamX", Floats.values(-30f, 0f, 30f)), KeyAxis("ParamY", Floats.values(0f, 1f))),
			keys.mapIndexed { cell, key -> KeyCell(Ints.values(cell % 3, cell / 3), MeshOffsets(Floats.wrap(FloatArray(rest.size) { key[it] - rest[it] }))) },
		)
		val mesh = mesh("UnderWarp", "Body", rest, 0f, 0f).copy(shapes = emptyList(), offsets = grid)
		return model(rig().copy(meshes = listOf(mesh))).also { file ->
			val source = file.drawables.getValue(mesh.id)
			source.positions = base
			Cmo3Import.editableMeshOf(source)!!.point = base.copyOf()
		}
	}

	private fun restOf(file: Cmo3Model): FloatArray = Cmo3Import.fromModelSource(file.source).meshes.single().geometry!!.positions.shared()

	/** An eye of 6 x 4 vertices, 0.2 wide and 0.1 high where it is [open], around ([x], 0.5) of the warp. */
	private fun eye(x: Float, open: Float, mirror: Boolean = false) = FloatArray(VERTICES * 4) { i ->
		val at = i / 2
		if (i % 2 == 0) x + (at % 6 / 5f - 0.5f) * (if (mirror) -0.2f else 0.2f) else 0.5f + (at / 6 / 3f - 0.5f) * 0.1f * open
	}

	/**
	 * The parent may take a mesh far from its base, as a mirrored copy of an eye shows. The key that comes nearest then is
	 * just the one that leans over there: here the closed one.
	 */
	@Test fun aMeshRestsAtItsDefaultKeyWhereverItsParentTakesIt() {
		val keys = listOf(0.68f to 1f, 0.7f to 1f, 0.72f to 1f, 0.6f to 0.1f, 0.6f to 0.1f, 0.6f to 0.1f).map { (x, open) -> eye(x, open, mirror = true) }
		assertContentEquals(keys[1], restOf(fileOf(keys, inWarp(eye(0.3f, 1f)))))
	}

	/** Of the keys that show the art as drawn the one nearest to the default is taken, not one that is turned aside as well. */
	@Test fun aMeshThatIsClosedByDefaultRestsAtTheNearestKeyThatIsOpen() {
		val keys = listOf(0.28f to 0.1f, 0.3f to 0.1f, 0.32f to 0.1f, 0.28f to 1f, 0.3f to 1f, 0.32f to 1f).map { (x, open) -> eye(x, open) }
		for (base in listOf(0.28f, 0.3f, 0.32f, 0.5f)) assertContentEquals(keys[4], restOf(fileOf(keys, inWarp(eye(base, 1f)))), "drawn at $base")
	}

	/** A little distortion is no reason to leave the default key. */
	@Test fun aMeshKeepsItsDefaultKeyWhenThatIsAlmostAsDrawn() {
		fun keys(open: Float) = listOf(open, open, open, 1f, 1f, 1f).map { eye(0.3f, it) }
		assertContentEquals(eye(0.3f, 0.95f), restOf(fileOf(keys(0.95f), inWarp(eye(0.3f, 1f)))))
		assertContentEquals(eye(0.3f, 1f), restOf(fileOf(keys(0.7f), inWarp(eye(0.3f, 1f)))))
	}

	/** One damaged number stays where it is: resting on it would spread it to every key. */
	@Test fun aKeyWithoutNumbersIsNoPlaceToRest() {
		val keys = List(6) { eye(0.28f + it * 0.01f, 1f) }
		val file = fileOf(keys, inWarp(eye(0.3f, 1f)))
		val default = file.drawables.getValue("UnderWarp").forms.single { it.points.contentEquals(keys[1]) }
		default.positions = keys[1].copyOf().also { it[3] = Float.NaN }
		val mesh = Cmo3Import.fromModelSource(file.source).meshes.single()
		assertTrue(mesh.geometry!!.positions.shared().all { it in 0f..1f }, "rests at a key that is whole")
		assertEquals(1, mesh.keyedPoints().sumOf { points -> points.count { it.isNaN() } })
	}

	@Test fun aMeshThatRestsFlatKeepsTheTrianglesItHasOnTheCanvas() {
		val ir = mouth(rest = closed)
		assertContentEquals(ir.meshes.single().geometry!!.indices.shared(), model(ir).drawables.getValue("UnderWarp").indices as IntArray)
	}

	@Test fun exportKeepsEveryKeyAndPutsTheBaseOnTheCanvas() {
		val ir = rig()
		val file = model(ir)
		for (mesh in ir.meshes) {
			val source = file.drawables.getValue(mesh.id)
			assertSamePoints(mesh.keyedPoints(), source.forms.map { it.points }, mesh.id)
			val canvas = mesh.onCanvas()
			assertTrue(canvas.indices.all { abs(canvas[it] - source.base[it]) <= 2e-3f }, "${mesh.id}: base on the canvas")
			assertContentEquals(source.base, Cmo3Import.editableMeshOf(source)!!.point as FloatArray, "${mesh.id}: editable mesh")
		}
	}

	@Test fun aPoseNamedForTheArtDecidesWhereTheBaseLies() {
		val ir = mouth(rest = open).copy(restPose = mapOf("ParamOpen" to 1f, "ParamX" to 30f))
		val wanted = inWarp(FloatArray(open.size) { i -> open[i] + if (i % 2 == 0) 0.05f else 0f })
		val base = model(ir).drawables.getValue("UnderWarp").base
		assertTrue(wanted.indices.all { abs(wanted[it] - base[it]) <= 2e-3f })
	}

	/** Without a pose named for its art, a mouth that is closed by default is written open, as it rests: closed it would lose its triangles. */
	@Test fun aMouthGoesThereAndBackWithItsArtOpen() {
		val file = model(mouth(rest = open))
		val imported = Cmo3Import.fromModelSource(file.source)
		assertEquals(emptyMap(), imported.restPose)
		val again = model(imported.copy(textures = rig().textures))
		val source = file.drawables.getValue("UnderWarp")
		val written = again.drawables.getValue("UnderWarp")
		assertTrue(source.base.indices.all { abs(source.base[it] - written.base[it]) <= 2e-3f }, "the base")
		assertContentEquals(source.indices as IntArray, written.indices as IntArray)
		assertContentEquals(restOf(file), restOf(again))
	}

	/**
	 * A project saved by an older import still has its meshes at rest on the canvas, in pixels. They are not to be put through
	 * the parent, whose 0..1 those pixels leave far behind. The warp is much wider than high, which the art is not.
	 */
	@Test fun aRigThatRestsOnTheCanvasIsWrittenWhereItLies() {
		fun flat(ir: RigIR) = ir.copy(deformers = ir.deformers.map { deformer ->
			if (deformer !is Deformer.Warp) deformer else deformer.copy(lattice = KeyGrid.single(
				LatticePoints(Floats.wrap(FloatArray(18) { i -> if (i % 2 == 0) 500f + 1500f * (i / 2 % 3) else 1300f + 400f * (i / 2 / 3) })),
			))
		})
		val drawnOpen = mapOf("ParamOpen" to 1f)
		for (old in listOf(restMeshesToCanvasSpace(flat(rig())), restMeshesToCanvasSpace(flat(mouth(rest = open)).copy(restPose = emptyMap()), drawnOpen))) {
			val file = model(old)
			for (mesh in old.meshes) {
				val rest = mesh.geometry!!.positions.shared()
				val source = file.drawables.getValue(mesh.id)
				assertTrue(rest.indices.all { abs(rest[it] - source.base[it]) <= 0.5f }, "${mesh.id} rests at ${rest.toList()}, its base is ${source.base.toList()}")
				assertSamePoints(mesh.keyedPoints(), source.forms.map { it.points }, mesh.id)
			}
		}
	}

	/** Meshes that take turns, each shown for a part of one parameter and none at its default, have no pose in common. */
	@Test fun hiddenMeshesAreWrittenWhereTheyLieOnTheCanvas() {
		val shown = mapOf("First" to Floats.values(1f, 1.5f), "Second" to Floats.values(2f, 2.5f), "Third" to Floats.values(2.75f, 3f))
		val ir = rig().let { ir ->
			val meshes = shown.entries.mapIndexed { index, (id, keys) ->
				val rest = eye(0.3f + 0.1f * index, 1f)
				mesh(id, "Body", rest, 0f, 0f).copy(
					shapes = emptyList(),
					offsets = KeyGrid(listOf(KeyAxis("ParamTurn", keys)), List(2) { KeyCell(Ints.values(it), MeshOffsets(Floats.wrap(FloatArray(rest.size)))) }),
				)
			}
			ir.copy(
				parameters = ir.parameters + Parameter("ParamTurn", "Turn", 0f, 3f, 0f), meshes = meshes,
				parts = listOf(Part("Part0", "Part0", children = meshes.map { ChildRef.MeshRef(it.id) })),
				textures = ir.textures.copy(bindings = meshes.associate { it.id to 0 }),
			)
		}
		for ((id, source) in model(ir).drawables) {
			val wanted = inWarp(ir.meshes.single { it.id == id }.geometry!!.positions.shared())
			assertTrue(wanted.indices.all { abs(wanted[it] - source.base[it]) <= 2e-3f }, "$id lies at ${source.base.toList()}")
		}
	}

	@Test fun anUnkeyedMeshIsWrittenWithTheOneFormItRestsIn() {
		val ir = rig().let { ir -> ir.copy(meshes = ir.meshes.map { it.copy(offsets = null, shapes = emptyList()) }) }
		val file = model(ir)
		for (mesh in ir.meshes) {
			val rest = mesh.geometry!!.positions.shared()
			val source = file.drawables.getValue(mesh.id)
			assertSamePoints(listOf(rest), source.forms.map { it.points }, mesh.id)
			// The page is 16 px wide and high; its art has to land under the base.
			val uvs = mesh.geometry!!.uvs.shared()
			val art = Cmo3Import.elementsOf(source._extensions).filterIsInstance<CTextureInputExtension>().flatMap { Cmo3Import.elementsOf(it._textureInputs) }
				.filterIsInstance<CTextureInput_TextureAtlasRegion>().single().inputImageLocalToCanvasTransform as CAffine
			for (v in 0 until VERTICES) {
				val x = uvs[v * 2] * 16f; val y = uvs[v * 2 + 1] * 16f
				assertEquals(source.base[v * 2], art.m00 * x + art.m01 * y + art.m02, 0.02f, "${mesh.id}: art of vertex $v")
				assertEquals(source.base[v * 2 + 1], art.m10 * x + art.m11 * y + art.m12, 0.02f, "${mesh.id}: art of vertex $v")
			}
		}
		val again = Cmo3Import.fromModelSource(file.source)
		for (mesh in ir.meshes) assertContentEquals(mesh.geometry!!.positions.shared(), again.meshes.single { it.id == mesh.id }.geometry!!.positions.shared())
	}

	/** Two meshes that share their art and rest alike under different parents lie apart on the canvas, where each needs its own copy. */
	@Test fun sharedArtIsCopiedForMeshesThatLieApartOnTheCanvas() {
		val ir = rig().let { ir ->
			val body = ir.deformers.first() as Deformer.Warp
			val beside = body.copy(id = "Beside", lattice = KeyGrid.single(LatticePoints(body.lattice!!.cells.single().form.points.shared().let { points ->
				Floats.wrap(FloatArray(points.size) { if (it % 2 == 0) points[it] + 400f else points[it] })
			})))
			val mesh = ir.meshes.first().copy(offsets = null, shapes = emptyList())
			ir.copy(deformers = ir.deformers + beside, meshes = listOf(mesh, mesh.copy(id = "Twin", parent = "Beside")))
		}
		val page = Cmo3Conversion.AtlasPage(ir.textures.pages.single().png.shared(), 16, 16)
		assertEquals(listOf("Twin"), Cmo3AtlasUndedup.undeduplicate(ir, listOf(page), ir.meshes.associate { it.id to 0 }).duplicatedDrawableIds)
	}

	@Test fun editingOneKeyOfAnOpenFileLeavesItsOtherNumbersAlone() {
		val file = editorFile()
		val before = file.drawables.mapValues { (_, source) -> source.base.copyOf() to source.forms.map { it.points.copyOf() } }
		val imported = Cmo3Import.fromModelSource(file.source)
		val edited = imported.copy(meshes = imported.meshes.map { mesh ->
			val grid = mesh.offsets!!
			if (mesh.id != "UnderWarp") mesh else mesh.copy(offsets = KeyGrid(grid.axes, grid.cells.mapIndexed { index, cell ->
				if (index != 5) cell
				else KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(cell.form.deltas.shared().copyOf().also { it[3] += 0.01f })))
			}))
		})
		Cmo3Export.apply(edited, file)
		for ((id, source) in file.drawables) {
			val (base, forms) = before.getValue(id)
			assertContentEquals(base, source.base, "$id: base")
			val changed = forms.flatMapIndexed { form, points -> points.indices.filter { points[it] != source.forms[form].points[it] }.map { form to it } }
			if (id == "UnderWarp") assertEquals(listOf(3), changed.map { it.second }, "$id: one coordinate of one form") else assertEquals(emptyList(), changed, id)
		}
	}

	@Test fun movingARestVertexOfAnOpenFileMovesItOnTheCanvasAndInEveryKey() {
		val file = editorFile()
		val source = file.drawables.getValue("UnderWarp")
		val base = source.base.copyOf(); val forms = source.forms.map { it.points.copyOf() }
		val imported = Cmo3Import.fromModelSource(file.source)
		val edited = imported.copy(meshes = imported.meshes.map { mesh ->
			val geometry = mesh.geometry!!
			if (mesh.id != "UnderWarp") mesh
			else mesh.copy(geometry = geometry.copy(positions = Floats.wrap(geometry.positions.shared().copyOf().also { it[5] += 0.01f })))
		})
		Cmo3Export.apply(edited, file)
		assertEquals(32f, source.base[5] - base[5], 0.5f, "0.01 of a warp 3200 px high")
		assertTrue(base.indices.all { it == 4 || it == 5 || base[it] == source.base[it] }, "the other vertices stay where the file has them")
		assertContentEquals(source.base, Cmo3Import.editableMeshOf(source)!!.point as FloatArray, "editable mesh")
		for ((index, form) in source.forms.withIndex()) for (i in forms[index].indices) {
			if (i == 5) assertEquals(forms[index][i] + 0.01f, form.points[i], 1e-6f) else assertEquals(forms[index][i], form.points[i])
		}
	}

	/** The parent may have moved or mirrored a mesh since its base was drawn. An edit follows the base then, in the file it was opened from. */
	@Test fun editsOfAnOpenFileKeepToItsBaseWhereverTheParentTakesTheMesh() {
		val keys = List(6) { eye(0.68f + it * 0.01f, 1f, mirror = true) }
		fun open() = fileOf(keys, inWarp(eye(0.3f, 1f)))
		val base = inWarp(eye(0.3f, 1f))

		// To the right on the canvas is to the left on the base, which is no mirror image.
		val moved = open()
		val imported = Cmo3Import.fromModelSource(moved.source)
		val mesh = imported.meshes.single()
		val geometry = mesh.geometry!!
		val rest = geometry.positions.shared().copyOf().also { it[4] += 0.01f; it[5] += 0.01f }
		Cmo3Export.apply(imported.copy(meshes = listOf(mesh.copy(geometry = geometry.copy(positions = Floats.wrap(rest))))), moved)
		val written = moved.drawables.getValue(mesh.id).base
		assertEquals(base[4] - 30f, written[4], 0.01f)
		assertEquals(base[5] + 32f, written[5], 0.01f)
		assertTrue(base.indices.all { it == 4 || it == 5 || base[it] == written[it] }, "the other vertices")

		// A vertex more, halfway between the first two.
		val split = open()
		fun more(points: Floats) = Floats.wrap(points.shared() + floatArrayOf((points[0] + points[2]) / 2, (points[1] + points[3]) / 2))
		val grid = mesh.offsets!!
		val finer = mesh.copy(
			geometry = MeshGeometry(more(geometry.positions), more(geometry.uvs), geometry.indices),
			offsets = KeyGrid(grid.axes, grid.cells.map { KeyCell(it.coordinate, MeshOffsets(more(it.form.deltas))) }),
		)
		Cmo3Export.apply(imported.copy(meshes = listOf(finer)), split)
		val wanted = more(Floats.of(base)).shared()
		val found = split.drawables.getValue(mesh.id).base
		assertEquals(wanted.size, found.size)
		assertTrue(wanted.indices.all { abs(wanted[it] - found[it]) <= 0.01f }, "the finer mesh lies at ${found.toList()}")
	}

	@Test fun movingARestVertexTogetherWithAKeyKeepsTheOtherForms() {
		val file = editorFile()
		val source = file.drawables.getValue("UnderWarp")
		val base = source.base.copyOf(); val forms = source.forms.map { it.points.copyOf() }
		val imported = Cmo3Import.fromModelSource(file.source)
		val mesh = imported.meshes.single { it.id == "UnderWarp" }
		val grid = mesh.offsets!!
		// The rest gives way to one key: every key but that one stays where it was.
		val shift = FloatArray(VERTICES * 2).also { it[5] = 0.01f }
		val edited = mesh.copy(
			geometry = mesh.geometry!!.copy(positions = Floats.wrap(mesh.geometry!!.positions.shared().let { rest -> FloatArray(rest.size) { rest[it] + shift[it] } })),
			offsets = KeyGrid(grid.axes, grid.cells.mapIndexed { index, cell ->
				if (index == 4) cell else KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(FloatArray(shift.size) { cell.form.deltas[it] - shift[it] })))
			}),
		)
		Cmo3Export.apply(imported.copy(meshes = imported.meshes.map { if (it.id == "UnderWarp") edited else it }), file)
		assertSamePoints(edited.keyedPoints(), source.forms.map { it.points }, "forms")
		assertTrue(base.indices.all { it == 4 || it == 5 || base[it] == source.base[it] }, "the other vertices stay where the file has them")
		assertTrue(source.base.all { it > 1f }, "the base is in pixels")
		for ((index, form) in source.forms.withIndex()) assertTrue(forms[index].indices.all { it == 5 || forms[index][it] == form.points[it] }, "form $index")
	}

	/** Under a warp 3000 px wide the tolerance for finding a glued vertex spans 3 px, so a layer copied beside the partner fits too. */
	@Test fun glueKeepsItsPartnerWhenACopyOfItLiesAPixelAway() {
		fun strip(id: String, parent: String?, left: Float): Mesh {
			val onCanvas = FloatArray(VERTICES * 2) { i -> if (i % 2 == 0) left + i / 2 % 2 * 40f else 3000f + i / 4 * 100f }
			val rest = if (parent == null) onCanvas else FloatArray(onCanvas.size) { i -> if (i % 2 == 0) (onCanvas[i] - 500f) / 3000f else (onCanvas[i] - 1300f) / 3200f }
			return mesh(id, parent, rest, 0f, 0f).copy(offsets = null, shapes = emptyList())
		}
		val meshes = listOf(strip("Arm", null, 2000f), strip("Copy", "Body", 2041f), strip("Hand", "Body", 2040f))
		fun pairs(rows: IntRange, armWeight: Float, otherWeight: Float) = rows.map { GluePair(it * 2 + 1, it * 2, armWeight, otherWeight) }
		fun CModelSource.seams() = Cmo3Import.readSeamRecords(this).associate { "${it.id}: ${it.meshA}-${it.meshB}" to it.pairs.toSet() }
		val toHand = Glue("ToHand", "Arm", "Hand", pairs(0..3, 1f, 0f))
		for (glues in listOf(listOf(toHand, Glue("ToCopy", "Arm", "Copy", pairs(2..5, 0.5f, 0.5f))), listOf(toHand))) {
			val ir = rig().let { ir ->
				ir.copy(
					parts = listOf(Part("Part0", "Part0", children = meshes.map { ChildRef.MeshRef(it.id) })),
					meshes = meshes,
					glues = glues,
					textures = ir.textures.copy(bindings = meshes.associate { it.id to 0 }),
				)
			}
			val file = model(ir).source
			val again = model(Cmo3Import.fromModelSource(file).copy(textures = ir.textures)).source
			assertEquals(file.seams(), again.seams())
			assertEquals(meshes.map { it.id }.toSet(), Cmo3GraphIndex(again).drawableByIdStr.keys)
		}
	}

	/** The vertices of a seam may lie closer together than that tolerance. Each keeps its own partner, also where one side has no weight. */
	@Test fun glueKeepsItsPairsWhereTheVerticesOfASeamLieDense() {
		fun strip(id: String, left: Float): Mesh {
			val onCanvas = FloatArray(VERTICES * 2) { i -> if (i % 2 == 0) left + i / 2 % 2 * 100f else 3000f + i / 4 * 2f }
			val rest = FloatArray(onCanvas.size) { i -> if (i % 2 == 0) (onCanvas[i] - 500f) / 3000f else (onCanvas[i] - 1300f) / 3200f }
			return mesh(id, "Body", rest, 0f, 0f).copy(offsets = null, shapes = emptyList())
		}
		val meshes = listOf(strip("Arm", 1900f), strip("Hand", 2000f))
		val ir = rig().let { ir ->
			ir.copy(
				parts = listOf(Part("Part0", "Part0", children = meshes.map { ChildRef.MeshRef(it.id) })),
				meshes = meshes,
				glues = listOf(Glue("Seam", "Arm", "Hand", List(VERTICES / 2) { row -> if (row % 2 == 0) GluePair(row * 2 + 1, row * 2, 1f, 0f) else GluePair(row * 2 + 1, row * 2, 0.5f, 0.5f) })),
				textures = ir.textures.copy(bindings = meshes.associate { it.id to 0 }),
			)
		}
		fun CModelSource.pairs() = Cmo3Import.readSeamRecords(this).flatMap { it.pairs }.toSet()
		val file = model(ir).source
		val again = model(Cmo3Import.fromModelSource(file).copy(textures = ir.textures)).source
		assertEquals(file.pairs(), again.pairs())
	}

	@Test fun aDeformPathKnowsItsPointsInBothSpaces() {
		val path = DeformPath("00000000-0000-0000-0000-000000000001", "UnderWarp",
			listOf(PathPoint(0, 1, 2, 1f, 0f, 0f), PathPoint(3, 4, 5, 1f, 0f, 0f)), 20f, 50f, closed = false, editLevel = 2)
		val ir = rig(listOf(path))
		val onCanvas = ir.meshes.single { it.id == "UnderWarp" }.onCanvas()
		val controller = Cmo3Import.elementsOf(model(ir).drawables.getValue("UnderWarp")._extensions).filterIsInstance<CControllerExtension>().single()
		val points = Cmo3Import.elementsOf(controller.controlPoints).filterIsInstance<CControllerPoint>()
		assertEquals(2, points.size)
		for ((point, vertex) in points.zip(listOf(0, 3))) {
			val canvas = point.pointOnCanvasForRecovery as GVector2
			assertEquals(onCanvas[vertex * 2], canvas.x, 0.01f)
			assertEquals(onCanvas[vertex * 2 + 1], canvas.y, 0.01f)
			assertTrue((point.posOnLocalOfDefaultKeyform as GVector2).let { it.x in 0f..1f && it.y in 0f..1f })
		}
	}

	private companion object {
		const val VERTICES = 12
	}
}
