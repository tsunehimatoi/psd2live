/**
 * Verifies that mesh influences, glue, and blend shapes survive SceneState round-trips and remeshing.
 */
package io.github.psd2live.core

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.Textures
import io.github.psd2live.rig.edit.MeshElement
import io.github.psd2live.rig.edit.withMeshTopologyEdit
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The influences of a mesh, among them the glue of an imported `.cmo3`, must come back out of a [SceneState]. */
class SceneInfluenceRestoreTest {
	private val move = ParameterId("ParamMove")
	private val leftId = DrawableId("Left")
	private val rightId = DrawableId("Right")
	private val stripIndices = intArrayOf(0, 1, 2, 1, 3, 2, 2, 3, 4, 3, 5, 4)

	/** Two columns of three vertices: the odd ones form the right side. */
	private fun strip(x: Float) = floatArrayOf(x, 0f, x + 16f, 0f, x, 16f, x + 16f, 16f, x, 32f, x + 16f, 32f)

	private fun drawable(id: DrawableId, x: Float, grid: KeyformGrid<MeshDeltaForm>? = null): Drawable {
		val positions = strip(x)
		val mesh = DrawableMesh(positions, FloatArray(positions.size) { positions[it] / 32f }, stripIndices)
		return Drawable(id, id.raw, null, BlendMode.Normal, emptyList(), mesh, grid, texturePage = 0)
	}

	private fun puppet(drawables: List<Drawable>, glues: List<Glue> = emptyList()) = PuppetModel(
		parameters = listOf(Parameter(move, "Move", 0f, 1f, 0f)),
		parts = emptyList(),
		deformers = emptyList(),
		drawables = drawables,
		rootChildren = drawables.map { OrgChild.Drawable(it.id) },
		rootPartId = null,
		glues = glues,
		canvasWidth = 32f,
		canvasHeight = 32f,
	)

	/** A `.cmo3` with two meshes glued along their common side; the left one also moves with a parameter. */
	private fun gluedCmo3(): ByteArray {
		val grid = KeyformGrid(
			axes = listOf(KeyformAxis(move, floatArrayOf(0f, 1f))),
			cells = listOf(
				KeyformCell(intArrayOf(0), MeshDeltaForm(FloatArray(12))),
				KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(12) { if (it % 2 == 0) 0f else 4f })),
			),
		)
		val glue = Glue(leftId, rightId, listOf(GluePair(1, 0, 0.5f, 0.5f), GluePair(3, 2, 0.5f, 0.5f), GluePair(5, 4, 0.5f, 0.5f)), id = "Seam")
		val model = puppet(listOf(drawable(leftId, 0f, grid), drawable(rightId, 16f)), listOf(glue))
		val png = PngCodec.write(RasterImage(32, 32, ByteArray(32 * 32 * 4) { 255.toByte() }))
		val ir = RigIrMapper.toIr(model).copy(
			textures = Textures(listOf(TexturePage(32, 32, Bytes.of(png))), mapOf(leftId.raw to 0, rightId.raw to 0)),
		)
		return Cmo3.write(Cmo3Target().convert(ir, ExportOptions("glued")).model)
	}

	private fun PuppetModel.influencesOf(id: DrawableId) = drawables.single { it.id == id }.influences

	/** What a scene gives back for [influences] on a mesh of six vertices, if it was saved without their vertex count. */
	private fun restored(vararg influences: DeformInfluence): List<String?> {
		val scene = Cmo3ModelImport.prepareLazyScene(gluedCmo3()).scene
		val model = puppet(listOf(drawable(leftId, 0f).copy(mesh = null, influences = influences.toList())))
		return SceneStateMapper.toPuppetModel(scene.copy(authoredVirtualBones = SceneStateMapper.encodeRigExtensions(model, emptyList())))
			.influencesOf(leftId).map { it.id }
	}

	private fun influence(id: String, weights: Int, rest: Int, deltas: Int = rest, vertices: IntArray = IntArray(0)) = DeformInfluence(
		source = InfluenceSource.DeformerChain(null),
		weights = FloatArray(weights) { 0.5f },
		vertexIndices = vertices,
		sourceRestPositions = FloatArray(rest * 2),
		localOffsets = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), MeshDeltaForm(FloatArray(deltas * 2))))),
		id = id,
	)

	@Test
	fun importedCmo3GlueSurvivesTheScene() {
		val bytes = gluedCmo3()
		val imported = Cmo3ModelImport.read(bytes).puppet
		val restored = SceneStateMapper.toPuppetModel(Cmo3ModelImport.prepareLazyScene(bytes).scene)

		for ((id, seam) in listOf(leftId to intArrayOf(1, 3, 5), rightId to intArrayOf(0, 2, 4))) {
			val expected = imported.influencesOf(id).single()
			assertContentEquals(seam, expected.vertexIndices, "the importer lists only the glued vertices of ${id.raw}")
			val actual = restored.influencesOf(id).single()
			assertContentEquals(expected.vertexIndices, actual.vertexIndices)
			assertContentEquals(expected.weights, actual.weights)
			assertContentEquals(expected.sourceRestPositions, actual.sourceRestPositions)
		}
		assertEquals(2, restored.influencesOf(rightId).single().localOffsets?.cells?.size, "the right mesh follows the keyforms of the left one")

		val pose = mapOf(move to 1f)
		val before = RigDeformationEvaluator().evaluate(imported, pose).worldPositions
		val after = RigDeformationEvaluator().evaluate(restored, pose).worldPositions
		for (id in listOf(leftId, rightId)) assertContentEquals(before.getValue(id), after.getValue(id))
		// World y points up.
		assertEquals(-2f, after.getValue(rightId)[1], 1e-4f, "the seam meets halfway")
	}

	@Test
	fun denseAndSparseInfluencesAreCheckedAgainstTheirOwnVertices() {
		val seam = intArrayOf(1, 3, 5)
		val dense = influence("dense", weights = 6, rest = 6)
		val sparse = influence("sparse", weights = 3, rest = 3, vertices = seam)

		assertEquals(listOf<String?>("dense"), restored(dense))
		assertEquals(listOf<String?>("sparse"), restored(sparse))
		assertEquals(listOf<String?>("sparse", "dense"), restored(sparse, dense), "a sparse influence says nothing about the vertex count of the mesh")
		assertEquals(
			listOf<String?>("dense", "sparse"),
			restored(
				dense,
				sparse,
				influence("dense, short rest", weights = 6, rest = 3, deltas = 6),
				influence("dense, short deltas", weights = 6, rest = 6, deltas = 3),
				influence("sparse, dense rest", weights = 3, rest = 6, deltas = 3, vertices = seam),
				influence("sparse, dense deltas", weights = 3, rest = 3, deltas = 6, vertices = seam),
				influence("sparse, missing weight", weights = 2, rest = 3, vertices = seam),
				influence("sparse, missing vertex", weights = 3, rest = 3, vertices = intArrayOf(1, 3, 6)),
			),
		)
	}

	private fun split(mesh: DrawableMesh, a: Int, b: Int) =
		requireNotNull(CanvasTopology.build(mesh, "subdivide", setOf(a, b), edges = setOf(MeshElement.Edge.of(a, b)))).edit

	private fun PuppetModel.shown(id: DrawableId, value: Float) =
		RigDeformationEvaluator().evaluate(this, mapOf(move to value)).worldPositions.getValue(id)

	@Test
	fun aVertexAddedBesideTheSeamStaysInPlace() {
		val model = SceneStateMapper.toPuppetModel(Cmo3ModelImport.prepareLazyScene(gluedCmo3()).scene)
		val mesh = model.drawables.single { it.id == rightId }.mesh!!

		// Halfway between a glued vertex and a free one: not part of the seam.
		val beside = model.withMeshTopologyEdit(rightId, split(mesh, 0, 1))
		assertContentEquals(intArrayOf(0, 2, 4), beside.influencesOf(rightId).single().vertexIndices)
		assertContentEquals(model.shown(rightId, 0f) + floatArrayOf(24f, -0f), beside.shown(rightId, 0f))
		assertContentEquals(model.shown(rightId, 1f) + floatArrayOf(24f, -0f), beside.shown(rightId, 1f))

		// Halfway between two glued vertices: on the seam, and it moves with them.
		val within = model.withMeshTopologyEdit(rightId, split(mesh, 0, 2))
		assertContentEquals(intArrayOf(0, 2, 4, 6), within.influencesOf(rightId).single().vertexIndices)
		assertContentEquals(model.shown(rightId, 1f) + floatArrayOf(16f, -10f), within.shown(rightId, 1f))
	}

	/** Two more vertices, the first of which moves the old ones up by one: on the outline, and outside beside the seam. */
	private fun remeshed(scene: SceneState): SceneState {
		val mesh = scene.requireMesh(leftId.raw)
		return SceneMutations.editMeshTopology(
			scene,
			leftId.raw,
			floatArrayOf(0f, 8f) + mesh.restPositions + floatArrayOf(18f, 16f),
			floatArrayOf(0f, 8f) + mesh.assetUvs + floatArrayOf(18f, 16f),
			mesh.indices.map { it + 1 }.toIntArray() + intArrayOf(0, 1, 3, 2, 7, 4),
		)
	}

	@Test
	fun glueFollowsARemesh() {
		val scene = Cmo3ModelImport.prepareLazyScene(gluedCmo3()).scene
		val before = SceneStateMapper.toPuppetModel(scene)
		val after = SceneStateMapper.toPuppetModel(remeshed(scene))

		assertContentEquals(intArrayOf(2, 4, 6), after.influencesOf(leftId).single().vertexIndices, "only the old seam is glued")
		for (value in listOf(0f, 1f)) {
			assertContentEquals(before.shown(leftId, value), after.shown(leftId, value).copyOfRange(2, 14))
			assertContentEquals(before.shown(rightId, value), after.shown(rightId, value))
		}
	}

	@Test
	fun blendShapesAndInfluencesFollowARemesh() {
		val shape = BlendShapeBinding(move, floatArrayOf(0f, 1f), 0, listOf(null, MeshForm(FloatArray(12) { it.toFloat() })))
		val influences = listOf(
			influence("dense", weights = 6, rest = 6),
			// Chained glue with a moving intensity takes away what an earlier link added.
			influence("sparse", weights = 3, rest = 3, vertices = intArrayOf(1, 3, 5)).copy(weights = floatArrayOf(-0.5f, 0.25f, 1.5f)),
		)
		val model = puppet(listOf(drawable(leftId, 0f).copy(influences = influences, blendShapes = listOf(shape))))
		val scene = Cmo3ModelImport.prepareLazyScene(gluedCmo3()).scene
			.copy(authoredVirtualBones = SceneStateMapper.encodeRigExtensions(model, emptyList()))
		val after = SceneStateMapper.toPuppetModel(remeshed(scene)).drawables.single { it.id == leftId }

		val old = FloatArray(12) { it.toFloat() }
		assertContentEquals(
			floatArrayOf(2f, 3f) + old + floatArrayOf(6f, 7f),
			after.blendShapes.single().forms[1]?.positionDeltas,
			"a new vertex moves like the place it was put on",
		)
		assertEquals(listOf<String?>("dense", "sparse"), after.influences.map { it.id })
		assertContentEquals(FloatArray(8) { 0.5f }, after.influences[0].weights)
		assertContentEquals(intArrayOf(2, 4, 6), after.influences[1].vertexIndices)
		assertContentEquals(floatArrayOf(-0.5f, 0.25f, 1.5f), after.influences[1].weights)
	}

	@Test
	fun glueOfAReplacedMeshIsDropped() {
		val scene = Cmo3ModelImport.prepareLazyScene(gluedCmo3()).scene
		// All glued indices still exist in the new mesh, but they mean other vertices.
		val replaced = scene.updateMesh(leftId.raw) {
			it.copy(restPositions = floatArrayOf(0f, 8f) + it.restPositions, assetUvs = floatArrayOf(0f, 8f) + it.assetUvs)
		}

		assertTrue(SceneStateMapper.toPuppetModel(replaced).influencesOf(leftId).isEmpty(), "glue must not end up on other vertices")
	}
}
