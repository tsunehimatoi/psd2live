/**
 * Verifies neutral-pose validation, .cmo3 round-trip rest spaces, UV preservation
 * when moving vertices, and canvas-space layer extraction for parented meshes.
 */
package io.github.psd2live.core

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A mesh rests in the space of its parent deformer, 0..1 under a warp, whether its rig was built from a PSD or read
 * from a .cmo3. What needs its place on the canvas, or its texels, has to take that into account.
 */
class ParentSpaceRestTest {
	/** 0..1 of the warp is (100, 200)..(300, 600) on the canvas, so the face covers (150, 300)..(250, 500). */
	private val scene = SceneState(
		canvasWidth = 400,
		canvasHeight = 800,
		deformers = listOf(
			WarpDeformerNode("Body", "Body", rows = 1, columns = 1, isQuadTransform = true,
				controlPoints = floatArrayOf(100f, 200f, 300f, 200f, 100f, 600f, 300f, 600f)),
		),
		meshes = listOf(
			ArtMeshNode("Face", "Face", AssetId("page"), parentDeformerId = "Body",
				restPositions = floatArrayOf(.25f, .25f, .75f, .25f, .75f, .75f, .25f, .75f),
				assetUvs = floatArrayOf(0f, 0f, 16f, 0f, 16f, 32f, 0f, 32f), indices = intArrayOf(0, 1, 2, 0, 2, 3)),
		),
		rootChildren = listOf(SceneChildRef.MeshRef("Face")),
	)

	@Test
	fun theNeutralPoseIsCheckedAgainstBoundsOnTheCanvas() {
		val rig = SceneStateMapper.toBuiltRig(scene)
		assertEquals(Bounds(150f, 300f, 250f, 500f), rig.sourceBoundsByDrawableId["Face"])
		assertEquals(emptyList(), RigIntegrityValidator.validateNeutralPose("scene", rig.puppet, rig.sourceBoundsByDrawableId).warnings)
	}

	/** A default key that takes a mesh away from its art is reported. One that closes it within its art is not. */
	@Test
	fun theNeutralPoseIsCheckedAgainstTheRest() {
		fun warnings(deltas: FloatArray): List<String> {
			val key = SceneKeyformEntry(SceneKeyformTargetKind.MESH, "Face", mapOf("P" to 0f), vertexDeltas = deltas)
			val rig = SceneStateMapper.toBuiltRig(scene.copy(parameters = listOf(SceneParameterNode("P", "P", 0f, 1f, 0f)), keyforms = listOf(key)))
			return RigIntegrityValidator.validateNeutralPose("scene", rig.puppet, rig.sourceBoundsByDrawableId).warnings
		}
		assertEquals(1, warnings(FloatArray(8) { if (it % 2 == 0) 2f else 0f }).size, "two warps to the right")
		assertEquals(emptyList(), warnings(floatArrayOf(0f, .2f, 0f, .2f, 0f, -.2f, 0f, -.2f)), "closed")
	}

	/** A project saved by an older .cmo3 import rests on the canvas, and its keys lead from there into the warp. */
	@Test
	fun aRigThatRestsOnTheCanvasIsCheckedWhereItLies() {
		val face = scene.meshes.single()
		val canvas = floatArrayOf(150f, 300f, 250f, 300f, 250f, 500f, 150f, 500f)
		fun warnings(shift: Float): List<String> {
			val deltas = FloatArray(8) { face.restPositions[it] - canvas[it] + if (it % 2 == 0) shift else 0f }
			val rig = SceneStateMapper.toBuiltRig(scene.copy(
				meshes = listOf(face.copy(restPositions = canvas)),
				keyforms = listOf(SceneKeyformEntry(SceneKeyformTargetKind.MESH, "Face", emptyMap(), vertexDeltas = deltas)),
			))
			return RigIntegrityValidator.validateNeutralPose("scene", rig.puppet, rig.sourceBoundsByDrawableId).warnings
		}
		assertEquals(emptyList(), warnings(shift = 0f))
		assertEquals(1, warnings(shift = 2f).size, "two warps to the right")
	}

	@Test
	fun aRigComesBackFromACmo3RestingWhereItDid() {
		// The mouth is closed by default and written with its art shown open; both have to survive.
		val character = Characters.mouthed()
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(character.source, character.config()), tileArt = true)
		val imported = Cmo3ModelImport.prepareLazyScene(Cmo3.write(Cmo3Target().convert(ir, ExportOptions("mouth")).model))
		assertTrue(imported.scene.meshes.any { it.parentDeformerId != null })
		for (mesh in imported.scene.meshes) {
			val rest = ir.meshes.single { it.id == mesh.id }.geometry!!.positions.shared()
			val farthest = rest.indices.maxOf { abs(rest[it] - mesh.restPositions[it]) }
			assertTrue(farthest <= 1e-6f, "${mesh.id} under ${mesh.parentDeformerId} rests $farthest off")
		}
		val rig = SceneStateMapper.toBuiltRig(imported.scene)
		assertEquals(emptyList(), RigIntegrityValidator.validateNeutralPose("cmo3", rig.puppet, rig.sourceBoundsByDrawableId).warnings)
	}

	/** A vertex in the middle is off the affine map from rest to texture that the corners share, as in a mesh whose rest is a pose. */
	private val posed = DrawableMesh(
		positions = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f, 0.5f, 0.6f),
		uvs = floatArrayOf(0f, 0f, 0.5f, 0f, 0.5f, 0.5f, 0f, 0.5f, 0.25f, 0.25f),
		indices = intArrayOf(0, 1, 4, 1, 2, 4, 2, 3, 4, 3, 0, 4),
	)

	@Test
	fun movingAVertexLeavesTheTexelsOfTheOthersAlone() {
		val moved = posed.movedBy(FloatArray(10).also { it[2] = 0.1f })
		assertContentEquals(posed.uvs.filterIndexed { i, _ -> i !in 2..3 }, moved.uvs.filterIndexed { i, _ -> i !in 2..3 })
		assertEquals(0.55f, moved.uvs[2], 1e-3f, "the moved vertex takes the texel of its new place")

		val node = ArtMeshNode("Posed", "Posed", AssetId("page"), restPositions = posed.positions, assetUvs = posed.uvs, indices = posed.indices)
		val edited = SceneMutations.editMeshVertices(SceneState(100, 100, meshes = listOf(node)), "Posed", moved.positions, preserveImage = true).meshes.single()
		assertContentEquals(moved.uvs, edited.assetUvs)
	}

	@Test
	fun layersOfAModelAreCutWhereTheirMeshesLieOnTheCanvas() {
		val page = AtlasPage.fromEncodedPng(PngCodec.write(RasterImage(16, 32, ByteArray(16 * 32 * 4) { -1 })))
		// Closed by default, but the art is drawn open.
		val closed = SceneKeyformEntry(SceneKeyformTargetKind.MESH, "Face", mapOf("P" to 0f), vertexDeltas = floatArrayOf(0f, .2f, 0f, .2f, 0f, -.2f, 0f, -.2f))
		val puppet = SceneStateMapper.toPuppetModel(scene.copy(
			meshes = scene.meshes.map { it.copy(assetUvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)) },
			parameters = listOf(SceneParameterNode("P", "P", 0f, 1f, 0f)), keyforms = listOf(closed),
		))
		val layers = Cmo3ModelImport.layers(Cmo3ModelImport.Document(puppet, PackedAtlas(listOf(page), emptyMap()), mapOf("Face" to 0), emptyList(), null), mapOf("Face" to "face"))
		assertEquals(LayerBounds(150, 300, 100, 200), layers.single().bounds)
	}
}
