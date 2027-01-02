/** A model of several meshes on one atlas page, imported from a CMO3 into both hosts, and what the tests of it ask the operations. */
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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

abstract class ImportedMeshStudio {
	@TempDir lateinit var temp: Path

	protected val context = WorkspaceOperationContext(MutationAuthor.AGENT)
	private var requests = 0

	/** A view and what it shows at points of the canvas. */
	protected class View(data: JsonObject, private val image: RasterImage) {
		val rect = data.getValue("canvasRect").jsonObject.let { rect -> listOf("left", "top", "right", "bottom").map { rect.getValue(it).jsonPrimitive.float } }

		fun shows(expected: List<Int>, x: Float, y: Float, message: String) {
			val column = ((x - rect[0]) / (rect[2] - rect[0]) * image.width).toInt(); val row = ((y - rect[1]) / (rect[3] - rect[1]) * image.height).toInt()
			val actual = List(4) { image.rgba[(row * image.width + column) * 4 + it].toInt() and 0xFF }
			val same = if (expected[3] == 0) actual[3] == 0 else expected.indices.all { abs(expected[it] - actual[it]) <= 24 }
			assertTrue(same, "$message: expected $expected at $x, $y, found $actual")
		}
	}

	protected suspend fun WorkspaceOperations.layer(id: String): View = render("view_render_layer") { put("layer_id", id) }

	protected suspend fun WorkspaceOperations.render(operation: String, request: JsonObjectBuilder.() -> Unit): View {
		val result = registry.invoke(operation, buildJsonObject { put("target_long_edge", 512); request() }, context)
		return View(result.data, PngCodec.read(result.images.single()))
	}

	/** Runs the edit [operation] on the current state, to the end when it is a job. */
	protected suspend fun WorkspaceOperations.commit(host: WorkspaceHost<*>, operation: String, request: JsonObjectBuilder.() -> Unit) {
		val result = registry.invoke(operation, buildJsonObject {
			put("state", host.stateToken()); put("project_id", host.snapshot().projectId); put("request_id", "${++requests}"); request()
		}, context).data
		if ("status" !in result) return
		val job = registry.invoke("job_wait", buildJsonObject { put("id", result.getValue("id")); put("timeout_ms", 30_000) }, context).data
		assertEquals("completed", job.getValue("status").jsonPrimitive.content, job.toString())
	}

	/** Adds an image of twelve by twelve in [color] around the point [x], [y], and returns its layer. */
	protected suspend fun WorkspaceOperations.addImage(host: WorkspaceHost<*>, color: List<Int>, x: Int, y: Int, reference: Boolean = false): String {
		val before = host.runtime.capture().document.source.layers.mapTo(HashSet()) { it.id.raw }
		val file = Files.write(temp.resolve("image.png"), PngCodec.write(RasterImage(12, 12, ByteArray(12 * 12 * 4) { color[it % 4].toByte() })))
		commit(host, "layer_import_images") {
			putJsonArray("paths") { add(file.toString()) }; putJsonArray("at") { add(x); add(y) }
			if (reference) put("as_reference", true)
		}
		return host.runtime.capture().document.source.layers.map { it.id.raw }.single { it !in before }
	}

	/** Runs [check] right after the import and with the atlas packed, in both hosts. */
	protected fun imported(check: suspend WorkspaceOperations.(String) -> Unit) = onHosts { host, name ->
		check("$name, right after the import")
		commit(host, "atlas_pack") { put("shape", "mesh") }
		check("$name, with its atlas packed")
	}

	protected fun onHeadless(canvas: Float = 64f, check: suspend WorkspaceOperations.(WorkspaceHost<*>) -> Unit) = runBlocking {
		val file = writeModel(temp.resolve("model.cmo3"), canvas)
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("headless")).use { host ->
				presentation.attach(host)
				host.importCmo3(file, Cmo3ImportMode.NEW, discardUnsaved = true)
				WorkspaceOperations(host).use { it.check(host) }
			}
		}
	}

	protected fun onHosts(check: suspend WorkspaceOperations.(WorkspaceHost<*>, String) -> Unit) = runBlocking {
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

	/** Meshes on one page whose patches touch each other, in the corner of 64 by 64 of a [canvas] as large or larger. */
	protected fun writeModel(path: Path, canvas: Float = 64f): Path {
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
			canvasWidth = canvas, canvasHeight = canvas,
		)
		val page = Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(PAGE, PAGE, pixels)), PAGE, PAGE)
		val converted = Cmo3Conversion.freshCmo3(RigIrMapper.toIr(puppet), listOf(page), drawables.associate { it.id.raw to 0 }, "Render", 0L, 0)
		Files.write(path, Cmo3.write(converted.model))
		return path
	}

	protected companion object {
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
