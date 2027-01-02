/** Verifies that canvases, panels and agents show and reach the meshes of an imported CMO3, which have no source layer. */
package io.github.psd2live.application

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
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
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.views.LayersTableView
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ImportedMeshVisibilityTest {
	@TempDir lateinit var temp: Path

	@Test
	fun theCanvasDrawsTheMeshesOfAnImportedModel() = imported { vm, _ ->
		assertEquals(listOf("Back", "Face", "Nose"), vm.state.value.drawnOnCanvas(), "right after the import")
		vm.packAtlas()
		assertEquals(listOf("Back", "Face", "Nose"), vm.state.value.drawnOnCanvas(), "with its atlas packed")
	}

	@Test
	fun theEyesOfTheHierarchyReachImportedMeshes() = imported { vm, _ ->
		onEdt { vm.setLayerVisibility("Nose", false) }
		assertEquals(listOf("Back", "Face"), vm.state.value.drawnOnCanvas(), "one mesh hidden")
		onEdt { vm.setLayerVisibility("Nose", true) }
		onEdt { vm.setDeformerVisibility("Head", false) }
		assertEquals(listOf("Back"), vm.state.value.drawnOnCanvas(), "the deformer above two of them hidden")
		onEdt { vm.setDeformerVisibility("Head", true) }

		onEdt { vm.isolateLayer("Face") }
		assertEquals(listOf("Face"), vm.state.value.drawnOnCanvas(), "one mesh alone")
		onEdt { vm.setAllLayersVisibility(false) }
		assertEquals(emptyList(), vm.state.value.drawnOnCanvas(), "all hidden")
		onEdt { vm.setLayerVisibility("Face", true) }
		onEdt { vm.invertLayerVisibility() }
		assertEquals(listOf("Back", "Hidden", "Nose"), vm.state.value.drawnOnCanvas(), "inverted")
		onEdt { vm.setAllLayersVisibility(true) }
		assertEquals(listOf("Back", "Face", "Hidden", "Nose"), vm.state.value.drawnOnCanvas(), "all shown")
	}

	@Test
	fun anEditKeepsImportedMeshesSelected() = imported { vm, _ ->
		onEdt { vm.selectLayers(listOf("Back", "Face")) }
		val before = vm.state.value.previewModel
		vm.packAtlas()
		assertEquals(false, vm.state.value.previewModel === before, "the edit published no new model")
		assertEquals(setOf("Back", "Face"), vm.state.value.selectedLayerIds)
		assertEquals("Face", vm.state.value.selectedLayerId)
	}

	/** The canvas checks its own selection against every new document, and an edit made on it is one. */
	@Test
	fun theCanvasKeepsImportedMeshesSelectedInANewDocument() = imported { vm, _ ->
		onEdt { vm.selectLayers(listOf("Back", "Face")) }
		onEdt { vm.canvasEditor.reconcileWithDocument() }
		assertEquals(setOf("Back", "Face"), vm.canvasEditor.objects)
		assertEquals(setOf("Back", "Face"), vm.state.value.selectedLayerIds)
		onEdt { vm.canvasEditor.objects = setOf("Back", "Gone") }
		onEdt { vm.canvasEditor.reconcileWithDocument() }
		assertEquals(setOf("Back"), vm.canvasEditor.objects, "what the document no longer has")
	}

	@Test
	fun theLayersPanelShowsAndHidesImportedMeshes() = imported { vm, _ ->
		vm.pressInTheLayersPanel("layers.popup.hideAll", shown = 3)
		assertEquals(emptyList(), vm.state.value.drawnOnCanvas(), "all hidden")
		vm.pressInTheLayersPanel("layers.popup.showAll", shown = 0)
		assertEquals(listOf("Back", "Face", "Hidden", "Nose"), vm.state.value.drawnOnCanvas(), "all shown")
		onEdt { vm.setLayerVisibility("Face", false) }
		vm.pressInTheLayersPanel("layers.popup.invertVisibility", shown = 3)
		assertEquals(listOf("Face"), vm.state.value.drawnOnCanvas(), "inverted")
	}

	/** All meshes share one draw order, as in most Cubism models: the tree, which lists the front first, decides. */
	@Test
	fun aClickTakesTheImportedMeshInFront() = imported { vm, _ ->
		val viewport = CanvasViewport(1.0, 0.0, 0.0, 64f, 64f)
		assertEquals(listOf("Face", "Nose"), onEdt { vm.canvasEditor.layerCandidates(Offset(44f, 44f), viewport) })
	}

	@Test
	fun agentsFindTheImportedMeshesAtAPoint() = imported { vm, workspace ->
		WorkspaceOperations(workspace.host).use { operations ->
			suspend fun found(hidden: Boolean = false) = operations.registry.invoke("workspace_spatial_query", buildJsonObject {
				putJsonArray("point") { add(44); add(44) }
				put("include_hidden", hidden)
			}, context).data.getValue("meshes").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }

			assertEquals(listOf("Face", "Nose"), found(), "front to back, right after the import")
			assertEquals(listOf("Face", "Nose", "Hidden"), found(hidden = true), "with the hidden mesh")
			vm.packAtlas()
			assertEquals(listOf("Face", "Nose"), found(), "with its atlas packed")
		}
	}

	@Test
	fun aMotionRenderShowsImportedMeshes() = imported { vm, workspace ->
		WorkspaceOperations(workspace.host, captureDirectory = temp.resolve("captures")).use { operations ->
			suspend fun frame(): BufferedImage = ImageIO.read(File(operations.registry.invoke("view_render_motion", buildJsonObject {
				putJsonArray("sweep") { for (time in 0..1) addJsonObject { put("time", time); putJsonObject("parameters") { put("ParamAngleX", time) } } }
				put("fps", 1); put("format", "frames"); put("target_long_edge", 64); put("background", "transparent")
			}, context).data.getValue("file_paths").jsonArray.first().jsonPrimitive.content))

			fun BufferedImage.shown() = mapOf("Back" to (16 to 16), "Face" to (36 to 36), "Nose" to (52 to 52)).filterValues { (x, y) -> getRGB(x, y) ushr 24 > 200 }.keys
			assertEquals(setOf("Back", "Face", "Nose"), frame().shown(), "right after the import")
			vm.packAtlas()
			assertEquals(setOf("Back", "Face", "Nose"), frame().shown(), "with its atlas packed")
		}
	}

	@Test
	fun aRenderShowsWhatTheCanvasShowsByDefault() = imported { vm, workspace ->
		WorkspaceOperations(workspace.host).use { operations ->
			assertEquals(listOf("Back", "Face", "Nose"), operations.renderedByDefault(), "right after the import")
			vm.packAtlas()
			assertEquals(listOf("Back", "Face", "Nose"), operations.renderedByDefault(), "with its atlas packed")
			onEdt { vm.setLayerVisibility("Nose", false) }
			assertEquals(listOf("Back", "Face"), operations.renderedByDefault(), "one mesh hidden on the canvas")
		}
	}

	@Test
	fun aRenderWithoutACanvasShowsImportedMeshesByDefault() = runBlocking {
		val file = writeModel(temp.resolve("model.cmo3"))
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("store")).use { host ->
				presentation.attach(host)
				host.importCmo3(file, Cmo3ImportMode.NEW, discardUnsaved = true)
				WorkspaceOperations(host).use { operations ->
					assertEquals(listOf("Back", "Face", "Nose"), operations.renderedByDefault(), "right after the import")
					val job = operations.registry.invoke("atlas_pack", buildJsonObject {
						put("shape", "mesh"); put("state", host.stateToken()); put("project_id", host.snapshot().projectId); put("request_id", "pack")
					}, context).data.getValue("id").jsonPrimitive.content
					val packed = operations.registry.invoke("job_wait", buildJsonObject { put("id", job); put("timeout_ms", 30_000) }, context).data
					assertEquals("completed", packed.getValue("status").jsonPrimitive.content, packed.toString())
					assertEquals(listOf("Back", "Face", "Nose"), operations.renderedByDefault(), "with its atlas packed")
				}
			}
		}
	}

	private val context = WorkspaceOperationContext(MutationAuthor.AGENT)

	private suspend fun WorkspaceOperations.renderedByDefault(): List<String> = registry.invoke("view_render_model", buildJsonObject {
		putJsonObject("viewport") { put("mode", "canvas_rect"); put("left", 0); put("top", 0); put("width", 64); put("height", 64) }
		put("target_long_edge", 128)
	}, context).data.getValue("includedLayerIds").jsonArray.map { it.jsonPrimitive.content }

	/** Presses the button named by [key] in the layers panel, which counts [shown] of the four meshes as visible. */
	@OptIn(ExperimentalComposeUiApi::class)
	private fun PSD2LiveViewModel.pressInTheLayersPanel(key: String, shown: Int) = onEdt {
		val scene = ImageComposeScene(width = 1200, height = 500, density = Density(1f)) { CompactToolTheme { LayersTableView(state.value, this) } }
		try {
			// The buttons get their labels once the panel knows its width.
			for (frame in 0L..2L) scene.render(frame * 16_000_000L).close()
			fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
			val all = scene.semanticsOwners.flatMap { nodes(it.rootSemanticsNode) }
			val texts = all.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
			assertEquals(true, tr("layers.summary", shown, 4, 0, 0) in texts, "the summary among $texts")
			val button = assertNotNull(all.firstOrNull { node ->
				SemanticsActions.OnClick in node.config && node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == tr(key) }
			}, "${tr(key)} among $texts")
			assertEquals(null, button.config.getOrNull(SemanticsProperties.Disabled), "${tr(key)} is disabled")
			assertNotNull(button.config.getOrNull(SemanticsActions.OnClick)?.action).invoke()
		} finally {
			scene.close()
		}
	}

	private fun imported(check: suspend (PSD2LiveViewModel, DesktopWorkspace) -> Unit) = runBlocking {
		val file = writeModel(temp.resolve("model.cmo3"))
		PSD2LiveViewModel().use { vm ->
			DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importCmo3(file, Cmo3ImportMode.NEW)
				check(vm, workspace)
			}
		}
	}

	private suspend fun PSD2LiveViewModel.packAtlas() {
		commitTextureEditNow(assertNotNull(textureSnapshot()).state, WorkspaceTextureEdit.SetBudget(pageSize = 1024))
		onEdt { arrangeAtlas(assertNotNull(textureSnapshot())) }
		withTimeout(30_000) { awaitTextureEdits() }
		assertEquals(false, assertNotNull(textureSnapshot()).atlas.auto)
		assertEquals(null, state.value.textureWorkspace.error)
	}

	/** What both canvas painters draw with the layers the state shows, by mesh. */
	private fun PSD2LiveState.drawnOnCanvas(): List<String> {
		val model = assertNotNull(previewModel)
		return ArtworkDrawList.build(model.rig.puppet.drawables, model.rig.layerIdByDrawableId, model.rig.pageByDrawableId, model.referenceLayerIds,
			{ it.drawOrder }, RigCanvasSupport.evaluateExact(model), ArtworkOptions(visibleLayerIds = effectiveVisibleLayerIds))
			.map { it.drawableId.raw }.sorted()
	}

	/** Four quads on one page: one on its own, two under a deformer, and one the model hides. */
	private fun writeModel(path: Path): Path {
		val pixels = ByteArray(64 * 64 * 4) { if (it % 4 == 3) -1 else 120 }
		val head = DeformerId("Head")
		fun quad(id: String, x: Float, y: Float, parent: DeformerId? = null, visible: Boolean = true) = Drawable(
			DrawableId(id), id, parent, BlendMode.Normal, emptyList(),
			DrawableMesh(floatArrayOf(x, y, x + 16f, y, x + 16f, y + 16f, x, y + 16f),
				floatArrayOf(.125f, .125f, .375f, .125f, .375f, .375f, .125f, .375f), intArrayOf(0, 1, 2, 0, 2, 3)),
			null, texturePage = 0, isVisible = visible)
		val drawables = listOf(quad("Back", 8f, 8f), quad("Face", 0f, 0f, head), quad("Nose", 8f, 8f, head), quad("Hidden", 40f, 40f, visible = false))
		val puppet = PuppetModel(
			parameters = listOf(Parameter(ParameterId("ParamAngleX"), "Angle X", -30f, 30f, 0f)), parts = emptyList(),
			deformers = listOf(Deformer.Rotation(head, "Head", null, null, 0f,
				KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(32f, 32f, 0f, 1f)))))),
			drawables = drawables, rootChildren = drawables.map { OrgChild.Drawable(it.id) }, rootPartId = null,
			canvasWidth = 64f, canvasHeight = 64f,
		)
		val page = Cmo3Conversion.AtlasPage(PngCodec.write(RasterImage(64, 64, pixels)), 64, 64)
		val converted = Cmo3Conversion.freshCmo3(RigIrMapper.toIr(puppet), listOf(page), drawables.associate { it.id.raw to 0 }, "Visibility", 0L, 0)
		Files.write(path, Cmo3.write(converted.model))
		return path
	}
}
