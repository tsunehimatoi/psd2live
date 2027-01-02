/** Verifies that the layer and context renders draw the meshes of an imported CMO3, which have no source layer. */
package io.github.psd2live.application

import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.SurfaceSlice
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.awt.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ImportedMeshRenderTest : ImportedMeshStudio() {
	@Test
	fun aLayerRenderDrawsTheArtOfAnImportedMesh() = imported { at ->
		layer("Back").let { back ->
			assertEquals(listOf(8f, 8f, 24f, 24f), back.rect, at)
			back.shows(RED, 12f, 16f, "$at: left half")
			back.shows(GREEN, 20f, 16f, "$at: right half, without the mesh in front of it")
		}
		layer("Face").let { face ->
			assertEquals(listOf(40f, 40f, 56f, 56f), face.rect, "$at: under its deformer")
			face.shows(BLUE, 43f, 43f, "$at: left half")
			face.shows(YELLOW, 51f, 42f, "$at: right half")
			face.shows(CLEAR, 54f, 54f, "$at: beside the triangle, where the page holds other art")
		}
		layer("Mouth").let { mouth ->
			assertEquals(listOf(8f, 28f, 24f, 36f), mouth.rect, "$at: open at rest, though closed by default")
			mouth.shows(RED, 12f, 32f, at)
			mouth.shows(GREEN, 20f, 32f, at)
		}
		layer("Hidden").shows(BLUE, 44f, 16f, "$at: a mesh the model hides")
	}

	@Test
	fun aLayerRenderKeepsTheArtWhateverItsDensity() = imported { at ->
		// Two page pixels to a canvas unit, each column of them its own colour.
		layer("Fine").let { fine ->
			fine.shows(WHITE, 12.25f, 48f, at)
			fine.shows(BLACK, 12.75f, 48f, at)
		}
		// Just as fine across, but a quarter of that down; and fine on the left of a mesh that is coarse on the right.
		for ((id, x, y) in listOf(Triple("Wide", 28f, 32f), Triple("Uneven", 30f, 3f))) layer(id).let { finer ->
			finer.shows(WHITE, x + .25f, y, "$at: $id")
			finer.shows(BLACK, x + .75f, y, "$at: $id")
		}
		// Three page pixels over forty canvas units, which no raster of that few pixels keeps the shape of.
		layer("Swatch").let { swatch ->
			assertEquals(listOf(10f, 58f, 50f, 61f), swatch.rect, at)
			swatch.shows(YELLOW, 30f, 59.5f, at)
		}
		layer("Clear").let { clear ->
			assertEquals(listOf(56f, 20f, 61f, 27f), clear.rect, at)
			clear.shows(CLEAR, 58f, 23f, at)
		}
	}

	@Test
	fun aContextRenderPutsAnImportedMeshAmongTheOthers() = imported { at ->
		val view = render("view_render_context") { put("layer_id", "Face"); put("object_scale", 0.17f) }
		// The focused mesh is tinted over its own art.
		view.shows(listOf(0, 125, 255, 255), 43f, 43f, "$at: the focused mesh")
		view.shows(RED, 12f, 16f, "$at: another mesh")
		view.shows(MAGENTA, 20f, 16f, "$at: the mesh in front of it, though listed before")
		view.shows(GREEN, 20f, 32f, "$at: a mesh at rest, as the focused one is")
		view.shows(CLEAR, 44f, 16f, "$at: a mesh the model hides")
		view.shows(CLEAR, 4f, 4f, "$at: no mesh, and no atlas page either")
	}

	@Test
	fun aContextShowsAnAddedImageWhereItsMeshLies() = onHeadless { host ->
		commit(host, "atlas_pack") { put("shape", "mesh") }
		val badge = addImage(host, ORANGE, 50, 10)
		commit(host, "layer_transform") { put("layer_id", badge); putJsonArray("translate") { add(-20); add(40) } }
		val view = render("view_render_context") { put("layer_id", badge); put("object_scale", 0.1f) }
		view.shows(listOf(107, 179, 148, 255), 30f, 52f, "the image where it was moved to")
		view.shows(CLEAR, 50f, 12f, "where it was before")
		view.shows(RED, 12f, 16f, "an imported mesh")
	}

	@Test
	fun aContextDrawsNoAtlasPageOnceTheImportedMeshesAreGone() = onHeadless { host ->
		commit(host, "atlas_pack") { put("shape", "mesh") }
		for (mesh in host.runtime.capture().model.rig.puppet.drawables.map { it.id.raw }) commit(host, "layer_delete") { put("layer_id", mesh) }
		val badge = addImage(host, ORANGE, 50, 10)
		val view = render("view_render_context") { put("layer_id", badge); put("object_scale", 0.1f) }
		view.shows(listOf(107, 179, 148, 255), 50f, 12f, "the image")
		view.shows(CLEAR, 12f, 12f, "where the page would lie")
	}

	@Test
	fun aContextLeavesOutAReferencePinnedToAnotherPose() = onHeadless { host ->
		commit(host, "atlas_pack") { put("shape", "mesh") }
		val reference = addImage(host, ORANGE, 32, 20, reference = true)
		suspend fun context() = render("view_render_context") { put("layer_id", "Back"); put("object_scale", 0.2f) }
		context().shows(ORANGE, 32f, 20f, "a reference of every pose")
		commit(host, "layer_pin_reference") { putJsonArray("layer_ids") { add(reference) }; putJsonObject("pin") { put("ParamOpen", 1) } }
		context().shows(CLEAR, 32f, 20f, "one of the open pose, while the default is closed")
	}

	@Test
	fun theSurroundingsKeepMasksAndSlicesAtRest() = onHeadless { host ->
		val model = host.runtime.capture().model
		val puppet = model.rig.puppet
		// By default the mask and the mesh under the slice are thirty units off, at rest they are where their art is.
		val away = KeyformGrid(listOf(KeyformAxis(ParameterId("ParamOpen"), floatArrayOf(0f, 1f))), listOf(
			KeyformCell(intArrayOf(0), MeshDeltaForm(FloatArray(8) { if (it % 2 == 0) 30f else 0f })), KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(8)))))
		for (inverted in listOf(false, true)) {
			val drawables = puppet.drawables.map {
				when (it.id.raw) {
					"Over" -> it.copy(geometryGrid = away)
					"Back" -> it.copy(maskedBy = listOf(DrawableId("Over")), invertMask = inverted)
					"Fine" -> it.copy(geometryGrid = away)
					else -> it
				}
			}
			val slice = SurfaceSlice(DrawableId("Slice"), "Slice", DrawableId("Fine"), intArrayOf(0, 1, 2),
				uvs = puppet.drawables.single { it.id.raw == "Over" }.mesh!!.uvs, drawOrder = 700f)
			val changed = puppet.copy(drawables = drawables, surfaceSlices = listOf(slice), rootChildren = puppet.rootChildren + OrgChild.Drawable(slice.id))
			val image = WorkspaceViewRenderer.restComposite(model.copy(rig = model.rig.copy(puppet = changed.withDerivedRenderRoot())),
				meshesAtRestOnCanvasRig(changed), setOf("Back", "Fine"))
			fun alpha(x: Int, y: Int) = image.getRGB(x, y) ushr 24
			assertEquals(if (inverted) 255 to 0 else 0 to 255, alpha(12, 16) to alpha(20, 16), "masked by the right half, inverted: $inverted")
			assertEquals(MAGENTA.take(3), Color(image.getRGB(20, 43)).let { listOf(it.red, it.green, it.blue) }, "the slice on its mesh")
			assertEquals(0, alpha(50, 43), "where its mesh is by default")
		}
	}

	@Test
	fun anUnknownLayerIsStillRefused() = imported { at ->
		for (operation in listOf("view_render_layer", "view_render_context")) {
			val refused = assertFailsWith<IllegalArgumentException>("$at: $operation") { render(operation) { put("layer_id", "Nobody") } }
			assertEquals("Layer not found: Nobody", refused.message, "$at: $operation")
		}
	}

	@Test
	fun aLayerRenderKeepsNoDecodedPage() = onHosts { host, name ->
		layer("Back")
		assertTrue(host.runtime.capture().model.atlas.pages.none { it.hasDecodedImage }, name)
	}
}
