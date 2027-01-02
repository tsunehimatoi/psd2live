/** Verifies that picking a layer and hitting an area go through the meshes in the order they are painted in, front to back. */
package io.github.psd2live.core

import io.github.psd2live.document.Bounds
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartComposite
import io.github.psd2live.rig.model.PartGroupMode
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.withDerivedRenderRoot
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals

class FrontToBackOrderTest {
	private val side = 8
	private val red = 0xffff0000.toInt()
	private val green = 0xff00ff00.toInt()

	/** A red and a green mesh over the whole canvas. [grouped] puts the red one in a part that orders what it holds as one. */
	private fun model(redOrder: Float, greenOrder: Float, grouped: Part.() -> Part = { this }): RigPreviewModel {
		val quad = DrawableMesh(floatArrayOf(0f, 0f, 8f, 0f, 0f, 8f, 8f, 8f), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), intArrayOf(0, 1, 2, 1, 3, 2))
		fun mesh(id: String, order: Float, page: Int) = Drawable(DrawableId(id), id, null, BlendMode.Normal, emptyList(), quad, null, drawOrder = order, texturePage = page)
		val drawables = listOf(mesh("red", redOrder, 0), mesh("green", greenOrder, 1))
		val part = Part(PartId("holder"), "Holder", listOf(OrgChild.Drawable(drawables[0].id))).grouped()
		val puppet = PuppetModel(emptyList(), listOf(part), emptyList(), drawables, listOf(OrgChild.Part(part.id), OrgChild.Drawable(drawables[1].id)),
			null, canvasWidth = 8f, canvasHeight = 8f).withDerivedRenderRoot()
		val pages = listOf(red, green).map { argb ->
			BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB).apply { for (y in 0 until 4) for (x in 0 until 4) setRGB(x, y, argb) }
		}
		val bounds = Bounds(0f, 0f, 8f, 8f)
		val analysis = PipelineAnalysis(WorkspaceSourceArt(side, side, emptyList(), emptyList()), emptyList(),
			RigAnchors(bounds, bounds, bounds, 4f, 4f, 4f, 6f, 6f, 7f), emptyList(), pages.first())
		return RigPreviewModel(analysis, PackedAtlas(pages.map { AtlasPage(it) }, emptyMap()),
			BuiltRig(puppet, emptyMap(), emptyMap(), drawables.associate { it.id.raw to it.id.raw }, 4f, 4f, 4f, 4f, emptyList()), PipelineConfig(),
			CubismRuntimeBundle.deferred { error("This fixture draws directly from its atlas") })
	}

	private fun painted(model: RigPreviewModel): String {
		val image = BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB)
		val graphics = image.createGraphics()
		try {
			RigCanvasSupport.paintPuppet(graphics, model.rig.puppet, model.atlas.pages.map { it.image }, RigCanvasSupport.evaluateExact(model),
				CanvasViewport(1.0, 0.0, 0.0, 8f, 8f))
		} finally { graphics.dispose() }
		return mapOf(red to "red", green to "green").getValue(image.getRGB(4, 4))
	}

	private fun check(front: String, model: RigPreviewModel) {
		val back = listOf("red", "green").single { it != front }
		val geometry = RigCanvasSupport.evaluateExact(model)
		assertEquals(front, painted(model), "painted in front")
		assertEquals(listOf(front, back), RigCanvasSupport.hitLayers(model, RigCanvasSupport.boundsByDrawable(geometry), 4f, 4f, geometry = geometry), "picked")
		val areas = listOf(RigHitArea("AreaRed", "Red", listOf("red")), RigHitArea("AreaGreen", "Green", listOf("green")))
		assertEquals("Area" + front.replaceFirstChar(Char::uppercase), RigHitAreas.areaAt(areas, model.rig.puppet, geometry, 4f, -4f)?.id, "hit")
	}

	@Test fun theHigherDrawOrderIsInFront() {
		check("red", model(redOrder = 600f, greenOrder = 500f))
		check("green", model(redOrder = 400f, greenOrder = 500f))
	}

	@Test fun ofEqualDrawOrdersTheLaterMeshIsInFront() = check("green", model(redOrder = 500f, greenOrder = 500f))

	@Test fun aPartThatGroupsItsDrawOrderMovesAsOne() {
		for (mode in listOf(PartGroupMode.Grouped, PartGroupMode.Isolated)) {
			check("red", model(redOrder = 100f, greenOrder = 500f) { copy(groupMode = mode, drawOrder = 600, composite = PartComposite()) })
			check("green", model(redOrder = 900f, greenOrder = 500f) { copy(groupMode = mode, drawOrder = 400, composite = PartComposite()) })
		}
	}

	@Test fun anOrderSetOnTheCanvasComesFirst() {
		val model = model(redOrder = 500f, greenOrder = 500f)
		val geometry = RigCanvasSupport.evaluateExact(model)
		assertEquals(listOf("red", "green"), RigCanvasSupport.hitLayers(model, RigCanvasSupport.boundsByDrawable(geometry), 4f, 4f,
			geometry = geometry, drawOrderOverrides = mapOf("red" to 501f)))
	}
}
