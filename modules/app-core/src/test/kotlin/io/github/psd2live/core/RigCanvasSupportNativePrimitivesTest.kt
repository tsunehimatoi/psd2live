/** Verifies RigCanvasSupport incremental evaluation invalidation for bones and surface slices, and host texture page fallback during painting. */
package io.github.psd2live.core

import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.shadowPortrait
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.rig.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.image.BufferedImage

class RigCanvasSupportNativePrimitivesTest {

	private val templateModel: RigPreviewModel by lazy {
		runBlocking { WorkspacePreviewBuilder().build(shadowPortrait()) }
	}

	private fun quadMesh(xOffset: Float = 0f): DrawableMesh = DrawableMesh(
		positions = floatArrayOf(
			xOffset, 0f,
			xOffset + 40f, 0f,
			xOffset + 40f, 40f,
			xOffset, 40f,
		),
		uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
		indices = intArrayOf(0, 1, 2, 0, 2, 3),
	)

	private fun solidPage(color: Color): BufferedImage =
		BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB).also { img ->
			val g = img.createGraphics()
			try {
				g.color = color
				g.fillRect(0, 0, 32, 32)
			} finally {
				g.dispose()
			}
		}

	private fun previewOf(
		puppet: PuppetModel,
		pageByDrawableId: Map<String, Int> = puppet.drawables.associate { it.id.raw to 0 },
		pages: List<AtlasPage> = templateModel.atlas.pages,
	): RigPreviewModel = templateModel.copy(
		atlas = templateModel.atlas.copy(pages = pages),
		rig = templateModel.rig.copy(
			puppet = puppet,
			pageByDrawableId = pageByDrawableId,
			layerIdByDrawableId = emptyMap(),
		),
	)

	@Test
	fun incrementalEvalInvalidatesOnBoneOrSurfaceSliceEdits() {
		val boneId = BoneId("bone_0")
		val paramBone = ParameterId("ParamBone0")
		val hostId = DrawableId("mesh_0")
		val sliceId = DrawableId("slice_0")
		val drawables = (0 until 8).map { i ->
			Drawable(
				id = DrawableId("mesh_$i"),
				name = "Mesh $i",
				parentDeformerId = null,
				blendMode = BlendMode.Normal,
				maskedBy = emptyList(),
				mesh = quadMesh(i * 50f),
				geometryGrid = null,
				influences = if (i == 0) listOf(
					DeformInfluence(InfluenceSource.Bone(boneId), floatArrayOf(1f, 1f, 1f, 1f), InfluenceBlendMode.SKIN_DQS),
				) else emptyList(),
				texturePage = 0,
			)
		}
		val boneA = Bone(
			id = boneId,
			name = "Bone 0",
			restX = 0f,
			restY = 0f,
			length = 40f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(paramBone, floatArrayOf(0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0f, 0f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(0f, 0f, 45f, 1f)),
				),
			),
		)
		val sliceA = SurfaceSlice(
			id = sliceId,
			name = "Slice 0",
			meshId = hostId,
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
			drawOrder = 510f,
			opacity = 0.4f,
		)
		val puppet0 = PuppetModel(
			parameters = listOf(Parameter(paramBone, "Bone 0", 0f, 1f, 0f)),
			parts = emptyList(),
			deformers = emptyList(),
			bones = listOf(boneA),
			drawables = drawables,
			surfaceSlices = listOf(sliceA),
			rootChildren = drawables.map { OrgChild.Drawable(it.id) } + OrgChild.Drawable(sliceId),
			rootPartId = null,
			canvasWidth = 500f,
			canvasHeight = 500f,
		).withDerivedRenderRoot()

		val pose = mapOf(paramBone to 1f)
		val g0 = RigCanvasSupport.evaluate(previewOf(puppet0), pose, transient = true)

		// 1. Edit bones list only (same drawables/parameters/deformers/renderRoot) -> must NOT return stale geometry.
		val boneB = boneA.copy(
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(paramBone, floatArrayOf(0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0f, 0f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(0f, 0f, 90f, 1f)),
				),
			),
		)
		val puppetBoneEdited = puppet0.copy(bones = listOf(boneB))
		val gBone = RigCanvasSupport.evaluate(previewOf(puppetBoneEdited), pose, transient = true)
		val exactBone = RigCanvasSupport.evaluateExact(previewOf(puppetBoneEdited), pose)
		assertArrayEquals(exactBone.worldPositions[hostId], gBone.worldPositions[hostId], 1e-4f)
		assertArrayEquals(exactBone.worldPositions[sliceId], gBone.worldPositions[sliceId], 1e-4f)
		assertTrue(
			kotlin.math.abs(gBone.worldPositions.getValue(hostId)[2] - g0.worldPositions.getValue(hostId)[2]) > 5f,
			"Bone edit must update evaluated positions rather than returning stale incremental cache",
		)

		// 2. Edit surfaceSlices list only -> must NOT return stale opacity/drawOrder.
		val puppetSliceEdited = puppetBoneEdited.copy(surfaceSlices = listOf(sliceA.copy(opacity = 0.9f, drawOrder = 620f)))
		val gSlice = RigCanvasSupport.evaluate(previewOf(puppetSliceEdited), pose, transient = true)
		assertEquals(0.9f, gSlice.opacity[sliceId]!!, 1e-5f)
		assertEquals(620f, gSlice.drawOrder[sliceId]!!, 1e-5f)
	}

	/** An edited deformer moves what hangs on it through bones and what follows it or them by weights. */
	@Test
	fun incrementalEvalFollowsAnEditedDeformerThroughBonesAndWeights() {
		fun pivot(x: Float) = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(x, 0f, 0f, 1f))))
		fun rotation(id: String, parent: String?, x: Float) =
			Deformer.Rotation(DeformerId(id), id, parent?.let(::DeformerId), null, 0f, pivot(x))
		fun skinned(source: InfluenceSource, mode: InfluenceBlendMode) = listOf(DeformInfluence(source, FloatArray(4) { 1f }, mode))
		val drawables = (0 until 12).map { i ->
			Drawable(
				id = DrawableId("mesh_$i"), name = "Mesh $i", blendMode = BlendMode.Normal, maskedBy = emptyList(),
				parentDeformerId = when (i) { 0 -> DeformerId("top"); 1 -> DeformerId("bone"); 2 -> DeformerId("low"); else -> null },
				mesh = quadMesh(i * 50f), geometryGrid = null, texturePage = 0,
				influences = when (i) {
					3 -> skinned(InfluenceSource.Bone(BoneId("bone")), InfluenceBlendMode.SKIN_LBS)
					4 -> skinned(InfluenceSource.DeformerChain(DeformerId("top")), InfluenceBlendMode.WEIGHTED_SUM)
					else -> emptyList()
				},
			)
		}
		val before = PuppetModel(
			parameters = emptyList(), parts = emptyList(), deformers = listOf(rotation("top", null, 0f), rotation("low", "bone", 0f)),
			bones = listOf(Bone(BoneId("bone"), "Bone", parent = "top", length = 40f)), drawables = drawables,
			rootChildren = drawables.map { OrgChild.Drawable(it.id) }, rootPartId = null, canvasWidth = 500f, canvasHeight = 500f,
		).withDerivedRenderRoot()
		val g0 = RigCanvasSupport.evaluate(previewOf(before), emptyMap(), transient = true)
		val after = before.copy(deformers = listOf(rotation("top", null, 30f), before.deformers[1]))
		val g1 = RigCanvasSupport.evaluate(previewOf(after), emptyMap(), transient = true)
		val exact = RigCanvasSupport.evaluateExact(previewOf(after), emptyMap())

		for (drawable in drawables) {
			assertArrayEquals(exact.worldPositions[drawable.id], g1.worldPositions[drawable.id], 1e-4f, drawable.id.raw)
		}
		assertTrue((0..2).all { g1.worldPositions.getValue(drawables[it].id)[0] != g0.worldPositions.getValue(drawables[it].id)[0] }, "The edit moves the meshes")
		assertSame(g0.worldPositions[drawables[7].id], g1.worldPositions[drawables[7].id], "An untouched mesh keeps its array")
	}

	@Test
	fun incrementalEvalRefreshesSurfaceSlicesWhenHostDrawableChanges() {
		val hostId = DrawableId("mesh_1")
		val sliceId = DrawableId("slice_1")
		val drawables = (0 until 8).map { i ->
			Drawable(
				id = DrawableId("mesh_$i"),
				name = "Mesh $i",
				parentDeformerId = null,
				blendMode = BlendMode.Normal,
				maskedBy = emptyList(),
				mesh = quadMesh(i * 50f),
				geometryGrid = null,
				texturePage = 0,
			)
		}
		val slice = SurfaceSlice(
			id = sliceId,
			name = "Slice 1",
			meshId = hostId,
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
			drawOrder = 520f,
		)
		val puppet0 = PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = drawables,
			surfaceSlices = listOf(slice),
			rootChildren = drawables.map { OrgChild.Drawable(it.id) } + OrgChild.Drawable(sliceId),
			rootPartId = null,
			canvasWidth = 500f,
			canvasHeight = 500f,
		).withDerivedRenderRoot()

		val g0 = RigCanvasSupport.evaluate(previewOf(puppet0), emptyMap(), transient = true)

		// Mutate only host mesh_1 (leaving all other drawables, bones, surfaceSlices === identical).
		val movedHost = drawables[1].copy(mesh = quadMesh(125f))
		val puppet1 = puppet0.copy(drawables = drawables.map { if (it.id == hostId) movedHost else it })
		val g1 = RigCanvasSupport.evaluate(previewOf(puppet1), emptyMap(), transient = true)

		assertNotSame(g0.worldPositions[hostId], g1.worldPositions[hostId])
		assertNotSame(g0.worldPositions[sliceId], g1.worldPositions[sliceId])
		assertSame(g1.worldPositions[hostId], g1.worldPositions[sliceId], "Updated slice should share host FloatArray")
		assertEquals(125f, g1.worldPositions.getValue(sliceId)[0], 1e-4f)
		assertSame(g0.worldPositions[DrawableId("mesh_5")], g1.worldPositions[DrawableId("mesh_5")], "Untouched mesh keeps FloatArray ref")
	}

	@Test
	fun paintTexturedRigAndPaintPuppetFallBackToHostTexturePageForSurfaceSlices() {
		val hostId = DrawableId("HostMesh")
		val sliceId = DrawableId("SliceMesh")
		// Host hidden so ONLY the slice paints pixels onto the target image!
		val host = Drawable(
			id = hostId,
			name = "Host",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = quadMesh(10f),
			geometryGrid = null,
			isVisible = false,
			texturePage = 1,
		)
		val slice = SurfaceSlice(
			id = sliceId,
			name = "Slice",
			meshId = hostId,
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
			isVisible = true,
			texturePage = -1,
		)
		val puppet = PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = listOf(host),
			surfaceSlices = listOf(slice),
			rootChildren = listOf(OrgChild.Drawable(hostId), OrgChild.Drawable(sliceId)),
			rootPartId = null,
			canvasWidth = 100f,
			canvasHeight = 100f,
		).withDerivedRenderRoot()
		val geom = RigDeformationEvaluator().evaluate(puppet, emptyMap())
		val viewport = CanvasViewport(scale = 1.0, offsetX = 0.0, offsetY = 0.0, canvasWidth = 100f, canvasHeight = 100f)

		val redPage = solidPage(Color(220, 30, 30, 255))
		val greenPage = solidPage(Color(30, 200, 40, 255))

		// 1. paintPuppet falls back from slice.texturePage (-1) -> host.texturePage (1 = green).
		val outPuppet = BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB)
		val g1 = outPuppet.createGraphics()
		try {
			RigCanvasSupport.paintPuppet(g1, puppet, listOf(redPage, greenPage), geom, viewport)
		} finally {
			g1.dispose()
		}
		val pxPuppet = Color(outPuppet.getRGB(30, 20), true)
		assertTrue(pxPuppet.alpha > 200 && pxPuppet.green > 150 && pxPuppet.red < 80, "paintPuppet should paint green host page, got $pxPuppet")

		// 2. paintTexturedRig falls back from missing pageByDrawableId[slice] & slice.texturePage=-1 -> pageByDrawableId[host] (0 = red).
		val atlasPages = listOf(
			AtlasPage(redPage, ByteArray(0)),
			AtlasPage(greenPage, ByteArray(0)),
		)
		val preview = previewOf(
			puppet = puppet.copy(drawables = listOf(host.copy(texturePage = -1))),
			pageByDrawableId = mapOf(hostId.raw to 0),
			pages = atlasPages,
		)
		val outRig = BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB)
		val g2 = outRig.createGraphics()
		try {
			RigCanvasSupport.paintTexturedRig(g2, preview, geom, viewport)
		} finally {
			g2.dispose()
		}
		val pxRig = Color(outRig.getRGB(30, 20), true)
		assertTrue(pxRig.alpha > 200 && pxRig.red > 150 && pxRig.green < 80, "paintTexturedRig should fall back to pageByDrawableId[host] (red), got $pxRig")
	}
}
