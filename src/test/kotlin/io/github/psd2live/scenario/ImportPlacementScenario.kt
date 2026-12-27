package io.github.psd2live.scenario

import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.application.WorkspaceRasterEdits
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.reboundTo
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.project.config
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * An accessory image imported onto a character: visible pixels immediately and across pixel rebuild / stale-inventory
 * rebind, moved and scaled, hung under the head and dragged back to root without rest drift, inserted in front of a
 * target layer, surviving reopen and moc3 export.
 */
@org.junit.jupiter.api.Tag("integration")
class ImportPlacementScenario {
	@TempDir lateinit var temp: Path

	@Test fun importVisibilityMoveHangUnderHeadRebuildAndReopen() = Studio.run(temp, Characters.head(physics = false), setOf(Studio.Check.REPLAY)) {
		val layer = importImages("import an accessory", listOf(Characters.disc(temp, "badge.png", 12)),
			insertion = ImageLayerInsertion(centre = 8f to 32f)).single()
		val badge = mesh(layer)
		assertVisible(now.model, layer, 8, 32)

		// Cached authored rigs with placeholder tile dimensions rebind to real texture pixels.
		val original = now.model
		val badInventory = original.rig.puppet.atlas.copy(tiles = original.rig.puppet.atlas.tiles.map {
			if (it.id == original.rig.puppet.drawables.single { d -> d.id.raw == badge }.atlasTileId) it.copy(width = 1, height = 1) else it
		})
		val pipeline = PSD2LivePipeline()
		val config = now.document.config()
		val restored = assertNotNull(pipeline.materializedPreview(now.document.source, config,
			original.authored.reboundTo(badInventory, original.rig.puppet.sources),
			pipeline.bindingKey(now.document.source, config), rebind = true))
		assertVisible(restored, layer, 8, 32)

		// Rebuilding mesh from pixels preserves triangulation and visibility.
		val beforeRebuild = puppet.drawables.single { it.id.raw == badge }.mesh!!
		edit("rebuild from pixels", WorkspaceRasterEdits.REBUILD_MESH, req("layer_id" to layer))
		val rebuilt = puppet.drawables.single { it.id.raw == badge }.mesh!!
		assertContentEquals(beforeRebuild.indices, rebuilt.indices)
		assertEquals(beforeRebuild.positions.size, rebuilt.positions.size)
		for (i in beforeRebuild.positions.indices) assertEquals(beforeRebuild.positions[i], rebuilt.positions[i], 1e-3f)
		assertVisible(now.model, layer, 8, 32)

		// Move, scale, reparent under head and back to root without rest drift.
		val imported = bounds(badge)
		val centre = { b: FloatArray -> (b[0] + b[2]) / 2 to (b[1] + b[3]) / 2 }
		edit("move and scale", "layer_transform", req("layer_id" to layer, "translate" to listOf(20, 10), "scale" to 1.5,
			"pivot" to centre(imported).toList()))
		val placed = bounds(badge)
		fun near(a: Float, b: Float) = abs(a - b) < 1.5f
		expect("moved", near(centre(placed).first, centre(imported).first + 20) && near(centre(placed).second, centre(imported).second + 10)) {
			"moved to ${placed.toList()} from ${imported.toList()}" }
		expect("scaled", near(placed[2] - placed[0], (imported[2] - imported[0]) * 1.5f)) { "scaled to ${placed.toList()}" }

		val head = puppet.drawables.single { it.id.raw == mesh("face") }.parentDeformerId!!.raw
		fun stays(label: String) = expect(label, bounds(badge).zip(placed).all { (a, b) -> abs(a - b) < 0.5f }) {
			"the badge moved at rest: ${placed.toList()} -> ${bounds(badge).toList()}" }
		edit("hang under head", "object_edit_appearance", req("edits" to listOf(mapOf("action" to "bind", "kind" to "mesh", "id" to badge,
			"parent_id" to head, "space" to "canvas"))))
		stays("under the head")
		expect("under the head", motion(badge, "ParamAngleZ", 30f) > 1.0) { "the badge does not tilt with the head" }
		edit("drag back to root", "object_edit_appearance", req("edits" to listOf(mapOf("action" to "bind", "kind" to "mesh", "id" to badge,
			"parent_id" to null, "space" to "canvas"))))
		stays("at the root")
		expect("at the root", motion(badge, "ParamAngleZ", 30f) < 0.01) { "the badge still follows the head" }

		// Anchored drop lands strictly above face draw order at drop centre.
		val faceOrder = puppet.drawables.single { it.id.raw == mesh("face") }.drawOrder
		val next = puppet.drawables.map { it.drawOrder }.filter { it > faceOrder }.minOrNull() ?: 1001f
		val pin = importImages("drop pin in front of face", listOf(Characters.disc(temp, "pin.png", 10)),
			insertion = ImageLayerInsertion(anchorLayerId = "face", centre = 32f to 24f)).single()
		val pinMesh = puppet.drawables.single { it.id.raw == mesh(pin) }
		expect("in front of face", pinMesh.drawOrder > faceOrder && pinMesh.drawOrder < next) { "drawn at ${pinMesh.drawOrder}" }
		expect("at drop centre", centre(bounds(mesh(pin))).let { near(it.first, 32f) && near(it.second, 24f) }) { "centred at ${centre(bounds(mesh(pin)))}" }

		reopen()
		stays("reopened")
		expect("order preserved", puppet.drawables.single { it.id.raw == mesh(pin) }.drawOrder == pinMesh.drawOrder) { "draw order changed on reopen" }
		assertNotNull(moc3().drawables.singleOrNull { it.id.raw == badge }?.mesh)
	}

	private fun assertVisible(model: RigPreviewModel, layer: String, x: Int, y: Int) {
		val drawable = model.rig.puppet.drawables.single { model.rig.layerIdByDrawableId[it.id.raw] == layer }
		val tile = model.rig.puppet.atlas.tiles.single { it.id == drawable.atlasTileId }
		assertTrue(tile.width > 1 && tile.height > 1, "The texture inventory must use the image raster, not the geometry placeholder")
		val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
		val graphics = image.createGraphics()
		try {
			RigCanvasSupport.paintTexturedRig(graphics, model, RigCanvasSupport.evaluateExact(model),
				CanvasViewport(1.0, 0.0, 0.0, 64f, 64f), visibleLayerIds = setOf(layer))
		} finally { graphics.dispose() }
		assertTrue(image.getRGB(x, y) ushr 24 > 200, "Newly imported pixels must be visible before rebuilding")
	}
}
