/** Verifies that the layer and context renders draw the meshes of an imported CMO3, which have no source layer. */
package io.github.psd2live.application

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.SurfaceSlice
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ImportedMeshRenderTest {
	@TempDir lateinit var temp: Path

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

	private val context = WorkspaceOperationContext(MutationAuthor.AGENT)

	/** A view and what it shows at points of the canvas. */
	private class View(data: JsonObject, private val image: RasterImage) {
		val rect = data.getValue("canvasRect").jsonObject.let { rect -> listOf("left", "top", "right", "bottom").map { rect.getValue(it).jsonPrimitive.float } }

		fun shows(expected: List<Int>, x: Float, y: Float, message: String) {
			val column = ((x - rect[0]) / (rect[2] - rect[0]) * image.width).toInt(); val row = ((y - rect[1]) / (rect[3] - rect[1]) * image.height).toInt()
			val actual = List(4) { image.rgba[(row * image.width + column) * 4 + it].toInt() and 0xFF }
			val same = if (expected[3] == 0) actual[3] == 0 else expected.indices.all { abs(expected[it] - actual[it]) <= 24 }
			assertTrue(same, "$message: expected $expected at $x, $y, found $actual")
		}
	}

	private suspend fun WorkspaceOperations.layer(id: String): View = render("view_render_layer") { put("layer_id", id) }

	private suspend fun WorkspaceOperations.render(operation: String, request: JsonObjectBuilder.() -> Unit): View {
		val result = registry.invoke(operation, buildJsonObject { put("target_long_edge", 512); request() }, context)
		return View(result.data, PngCodec.read(result.images.single()))
	}

	/** Runs the edit [operation] on the current state, to the end when it is a job. */
	private suspend fun WorkspaceOperations.commit(host: WorkspaceHost<*>, operation: String, request: JsonObjectBuilder.() -> Unit) {
		val result = registry.invoke(operation, buildJsonObject {
			put("state", host.stateToken()); put("project_id", host.snapshot().projectId); put("request_id", "$operation ${host.stateToken()}"); request()
		}, context).data
		if ("status" !in result) return
		val job = registry.invoke("job_wait", buildJsonObject { put("id", result.getValue("id")); put("timeout_ms", 30_000) }, context).data
		assertEquals("completed", job.getValue("status").jsonPrimitive.content, job.toString())
	}

	/** Adds an image of twelve by twelve in [color] around the point [x], [y], and returns its layer. */
	private suspend fun WorkspaceOperations.addImage(host: WorkspaceHost<*>, color: List<Int>, x: Int, y: Int, reference: Boolean = false): String {
		val before = host.runtime.capture().document.source.layers.mapTo(HashSet()) { it.id.raw }
		val file = Files.write(temp.resolve("image.png"), PngCodec.write(RasterImage(12, 12, ByteArray(12 * 12 * 4) { color[it % 4].toByte() })))
		commit(host, "layer_import_images") {
			putJsonArray("paths") { add(file.toString()) }; putJsonArray("at") { add(x); add(y) }
			if (reference) put("as_reference", true)
		}
		return host.runtime.capture().document.source.layers.map { it.id.raw }.single { it !in before }
	}

	/** Runs [check] right after the import and with the atlas packed, in both hosts. */
	private fun imported(check: suspend WorkspaceOperations.(String) -> Unit) = onHosts { host, name ->
		check("$name, right after the import")
		commit(host, "atlas_pack") { put("shape", "mesh") }
		check("$name, with its atlas packed")
	}

	private fun onHeadless(check: suspend WorkspaceOperations.(WorkspaceHost<*>) -> Unit) = runBlocking {
		val file = writeModel(temp.resolve("model.cmo3"))
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("headless")).use { host ->
				presentation.attach(host)
				host.importCmo3(file, Cmo3ImportMode.NEW, discardUnsaved = true)
				WorkspaceOperations(host).use { it.check(host) }
			}
		}
	}

	private fun onHosts(check: suspend WorkspaceOperations.(WorkspaceHost<*>, String) -> Unit) = runBlocking {
		onHeadless { host -> check(host, "headless") }
		val file = writeModel(temp.resolve("model.cmo3"))
		PSD2LiveViewModel().use { vm ->
			DesktopWorkspace(vm, temp.resolve("desktop")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importCmo3(file, Cmo3ImportMode.NEW)
				WorkspaceOperations(workspace.host).use { it.check(workspace.host, "desktop") }
			}
		}
	}

	/** Meshes on one page whose patches touch each other, on a canvas of 64 by 64. */
	private fun writeModel(path: Path): Path {
		val pixels = ByteArray(PAGE * PAGE * 4)
		fun paint(left: Int, top: Int, width: Int, height: Int, color: (Int) -> List<Int>) {
			for (y in top until top + height) for (x in left until left + width) for (channel in 0..3) {
				pixels[(y * PAGE + x) * 4 + channel] = color(x - left)[channel].toByte()
			}
		}
		paint(0, 0, 16, 16) { if (it < 8) RED else GREEN }
		paint(16, 0, 16, 16) { if (it < 8) BLUE else YELLOW }
		paint(32, 0, 32, 32) { if (it % 2 == 0) WHITE else BLACK }
		paint(64, 0, 16, 16) { MAGENTA }
		paint(80, 0, 8, 8) { YELLOW }

		val open = ParameterId("ParamOpen")
		val head = DeformerId("Head")
		val outline = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		/** [canvas] and [page] are left, top, width and height. */
		fun mesh(id: String, canvas: List<Float>, page: List<Float>, parent: DeformerId? = null, indices: IntArray = intArrayOf(0, 1, 2, 0, 2, 3),
		         closed: FloatArray? = null, drawOrder: Float = 500f, visible: Boolean = true): Drawable {
			fun place(rect: List<Float>, scale: Float) = FloatArray(8) { (rect[it % 2] + outline[it] * rect[it % 2 + 2]) * scale }
			return Drawable(DrawableId(id), id, parent, BlendMode.Normal, emptyList(), DrawableMesh(place(canvas, 1f), place(page, 1f / PAGE), indices),
				closed?.let { KeyformGrid(listOf(KeyformAxis(open, floatArrayOf(0f, 1f))),
					listOf(KeyformCell(intArrayOf(0), MeshDeltaForm(it)), KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(8))))) },
				drawOrder = drawOrder, texturePage = 0, isVisible = visible)
		}
		val twoColours = listOf(0f, 0f, 16f, 16f)
		val drawables = listOf(
			mesh("Over", listOf(16f, 8f, 8f, 16f), listOf(64f, 0f, 16f, 16f), drawOrder = 600f),
			mesh("Back", listOf(8f, 8f, 16f, 16f), twoColours),
			mesh("Face", listOf(0f, 0f, 16f, 16f), listOf(16f, 0f, 16f, 16f), parent = head, indices = intArrayOf(0, 1, 3)),
			mesh("Mouth", listOf(8f, 28f, 16f, 8f), twoColours, closed = floatArrayOf(0f, 4f, 0f, 4f, 0f, -4f, 0f, -4f)),
			mesh("Hidden", listOf(40f, 8f, 16f, 16f), listOf(16f, 0f, 16f, 16f), visible = false),
			mesh("Fine", listOf(8f, 40f, 16f, 16f), listOf(32f, 0f, 32f, 32f)),
			mesh("Swatch", listOf(10f, 58f, 40f, 3f), listOf(82f, 2f, 3f, 2f)),
			mesh("Clear", listOf(56f, 20f, 5f, 7f), listOf(32f, 64f, 32f, 32f)),
			mesh("Wide", listOf(24f, 24f, 16f, 16f), listOf(32f, 0f, 32f, 8f)),
			mesh("Uneven", listOf(26f, 0f, 8f, 6f), listOf(32f, 0f, 16f, 12f)).let { left ->
				val fine = left.mesh!!
				left.copy(mesh = DrawableMesh(fine.positions + floatArrayOf(38f, 0f, 38f, 6f),
					fine.uvs + floatArrayOf(50f / PAGE, 0f, 50f / PAGE, 12f / PAGE), fine.indices + intArrayOf(1, 4, 5, 1, 5, 2)))
			},
		)
		val puppet = PuppetModel(
			parameters = listOf(Parameter(open, "Open", 0f, 1f, 0f)), parts = emptyList(),
			deformers = listOf(Deformer.Rotation(head, "Head", null, null, 0f,
				KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(40f, 40f, 0f, 1f)))))),
			drawables = drawables, rootChildren = drawables.map { OrgChild.Drawable(it.id) }, rootPartId = null,
			canvasWidth = 64f, canvasHeight = 64f,
		)
		val page = Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(PAGE, PAGE, pixels)), PAGE, PAGE)
		val converted = Cmo3Conversion.freshCmo3(RigIrMapper.toIr(puppet), listOf(page), drawables.associate { it.id.raw to 0 }, "Render", 0L, 0)
		Files.write(path, Cmo3.write(converted.model))
		return path
	}

	private companion object {
		const val PAGE = 128
		val RED = listOf(255, 0, 0, 255)
		val GREEN = listOf(0, 255, 0, 255)
		val BLUE = listOf(0, 0, 255, 255)
		val YELLOW = listOf(255, 255, 0, 255)
		val MAGENTA = listOf(255, 0, 255, 255)
		val ORANGE = listOf(255, 128, 0, 255)
		val WHITE = listOf(255, 255, 255, 255)
		val BLACK = listOf(0, 0, 0, 255)
		val CLEAR = listOf(0, 0, 0, 0)
	}
}
