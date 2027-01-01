/**
 * Shared fixture builders, headless Compose scene probe, and PSD helpers for PSD guide tests.
 */
package io.github.psd2live.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.toSize
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.MeshComponentSplit
import io.github.psd2live.core.NativePreview
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.AppPrompt
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.state.PsdImportMode
import io.github.psd2live.ui.theme.CompactToolTheme
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.BindingGuidePreview
import io.github.psd2live.ui.views.GuideRigCanvas
import io.github.psd2live.ui.views.GuideRigRenderers
import io.github.psd2live.ui.views.MeshGuideLayerGeometry
import io.github.psd2live.ui.views.MeshGuidePreview
import io.github.psd2live.ui.views.SplitGuidePreview
import io.github.psd2live.ui.views.guidePointer
import io.github.psd2live.ui.views.guideRigFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.Bitmap
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail

internal object PsdGuideTestFixtures {
	/** The canvases of the steps that pick layers, around [middle] of a scene of 840 by 600, and the eyes as their selection. */
	class CanvasStep(
		val name: String,
		val middle: Offset,
		val preview: @Composable () -> Unit,
		val select: () -> Unit,
		val hasSelection: () -> Boolean,
		val clear: () -> Unit,
	)

	/** Guide views rendered headless: reads pixels, and finds what to click by its text. */
	@OptIn(ExperimentalComposeUiApi::class)
	class SceneProbe(width: Int, height: Int, context: CoroutineContext, content: @Composable () -> Unit) : AutoCloseable {
		private val scene = ImageComposeScene(width, height, density = Density(1f), coroutineContext = context) {
			CompactToolTheme { content() }
		}
		private var time = 0L

		fun pixels(vararg points: Pair<Int, Int>): List<Int> {
			Snapshot.sendApplyNotifications()
			time += 1_000_000_000
			return scene.render(time).use { image ->
				Bitmap().use { bmp ->
					bmp.allocN32Pixels(image.width, image.height)
					image.readPixels(bmp, 0, 0)
					points.map { (x, y) -> bmp.getColor(x, y) }
				}
			}
		}

		/** Renders until [done], as work in the background reaches the scene between frames. */
		suspend fun until(failure: String, done: () -> Boolean) {
			repeat(500) {
				pixels()
				if (done()) return
				delay(10)
			}
			fail(failure)
		}

		fun move(point: Offset) = scene.sendPointerEvent(PointerEventType.Move, point)

		fun click(point: Offset) {
			move(point)
			scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
			scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
		}

		/** Drags from [from] by [by], in steps as a hand does. */
		fun drag(from: Offset, by: Offset, button: PointerButton = PointerButton.Primary) {
			move(from)
			scene.sendPointerEvent(PointerEventType.Press, from, button = button)
			for (step in 1..10) move(from + by * (step / 10f))
			scene.sendPointerEvent(PointerEventType.Release, from + by, button = button)
		}

		/** Turns the wheel by [notches], positive ones towards the user. */
		fun wheel(at: Offset, notches: Float) {
			move(at)
			scene.sendPointerEvent(PointerEventType.Scroll, at, scrollDelta = Offset(0f, notches))
		}

		@OptIn(InternalComposeUiApi::class)
		fun key(key: Key) {
			scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
			scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
		}

		private fun find(text: String): SemanticsNode? {
			fun find(node: SemanticsNode): SemanticsNode? =
				if (node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }) node
				else node.children.firstNotNullOfOrNull(::find)
			pixels()
			return scene.semanticsOwners.firstNotNullOfOrNull { find(it.rootSemanticsNode) }
		}

		fun has(text: String): Boolean = find(text) != null

		/** Where [text] is laid out, whether or not anything clips it. */
		fun bounds(text: String): Rect = assertNotNull(find(text), "No '$text' there").let { Rect(it.positionInRoot, it.size.toSize()) }

		fun at(text: String): Offset = bounds(text).center

		fun click(text: String) = click(at(text))

		override fun close() = scene.close()
	}

	fun checkerBackgroundArgb(): Set<Int> = setOf(ToolColors.Dark.checkerLight.toArgb(), ToolColors.Dark.checkerDark.toArgb())

	suspend fun canvasSteps(temp: Path, vm: PSD2LiveViewModel): List<CanvasStep> {
		vm.openExternalFile(Characters.eyesPsd(temp).toString())
		val guide = vm.psdGuide
		settled(guide)
		if (!guide.splitScanned) { guide.scan(); settled(guide) }
		val source = assertNotNull(guide.source)
		val keymap = vm.state.value.keymap
		val eyes = guide.splitItems.single().offer.layerId
		return listOf(
			CanvasStep(
				"Split", Offset(420f, 300f), { SplitGuidePreview(guide, source, keymap) },
				{ guide.showSplitPreview(eyes) }, { guide.splitFocus == eyes }, { guide.showSplitPreview(null) },
			),
			CanvasStep(
				"Mesh", Offset(530f, 300f), { MeshGuidePreview(guide, source, keymap) },
				{ guide.selectMeshLayer(eyes) }, { guide.meshFocus == eyes }, { guide.selectMeshLayer(null) },
			),
			CanvasStep(
				"Binding", Offset(420f, 300f), { BindingGuidePreview(guide, source, keymap) },
				{ guide.bindingFocus = listOf(eyes) }, { guide.bindingFocus == listOf(eyes) }, { guide.bindingFocus = emptyList() },
			),
		)
	}

	@OptIn(ExperimentalComposeUiApi::class)
	suspend fun verifyTrackingOnCanvas(
		preview: WorkspacePsdGuide.Preview,
		axis: ParameterId,
		padValue: Float,
	) {
		val pose = mapOf(axis to padValue)
		NativePreview.evaluate(preview.model, pose, allowSchedule = true)
		NativePreview.awaitIdle()
		var cursor by mutableStateOf<Offset?>(null)
		GuideRigRenderers().use { renderers ->
			val scene = ImageComposeScene(96, 64, density = Density(1f), coroutineContext = currentCoroutineContext()) {
				GuideRigCanvas(
					guideRigFrame(preview, pose, cursor),
					renderers,
					Modifier.fillMaxSize().guidePointer(true) { cursor = it },
				)
			}
			try {
				fun snapshot(time: Long): ByteArray = scene.render(time).use { image ->
					Bitmap().use { bmp ->
						bmp.allocN32Pixels(image.width, image.height)
						image.readPixels(bmp, 0, 0)
						requireNotNull(bmp.readPixels())
					}
				}
				val base = snapshot(0)
				scene.sendPointerEvent(PointerEventType.Move, Offset(90f, 32f))
				val tracked = snapshot(16_000_000)
				assertNotNull(cursor)
				assertFalse(base.contentEquals(tracked), "Pointer tracking must move the rendered rig")
				scene.sendPointerEvent(PointerEventType.Exit, Offset(97f, 32f))
				val restored = snapshot(32_000_000)
				assertNull(cursor)
				assertContentEquals(base, restored, "Leaving the canvas must restore the pad's pose")
			} finally {
				scene.close()
			}
		}
	}

	fun layer(guide: PsdGuideState, name: String): ClassifiedLayer = assertNotNull(guide.bindings).layers.single { it.source.name == name }

	/** The layer's own colour at a canvas point, as Compose packs it. */
	fun pixel(layer: ClassifiedLayer, point: Pair<Int, Int>): Int = layer.source.textureLayer.let { texture ->
		val o = ((point.second - texture.bounds.top) * texture.raster.width + point.first - texture.bounds.left) * 4
		fun channel(i: Int) = texture.raster.rgba[o + i].toInt() and 0xff
		(channel(3) shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
	}

	/** [actual] is [top] drawn with [alpha] over [bottom], give or take the rounding. */
	fun assertMix(top: Int, bottom: Int, alpha: Float, actual: Int) {
		for (shift in listOf(16, 8, 0)) {
			fun channel(color: Int) = color shr shift and 0xff
			val expected = channel(top) * alpha + channel(bottom) * (1 - alpha)
			assertEquals(expected, channel(actual).toFloat(), 2f, "%08x with %.2f over %08x, but got %08x".format(top, alpha, bottom, actual))
		}
	}

	fun eyeWhitePsdFromEyes(temp: Path, eyesPath: Path, names: Set<String>, fileName: String): Path =
		eyeWhitePsd(temp, PsdReader.read(Files.readAllBytes(eyesPath)), names, fileName)

	fun eyeWhitePsd(temp: Path, source: SourceArt, names: Set<String>, fileName: String): Path {
		val layers = source.layers.mapNotNull { layer ->
			when (layer.name) {
				"face" -> layer
				in names -> object : SourceLayer by layer { override val name = "eyewhite" }
				else -> null
			}
		}
		return Files.write(temp.resolve(fileName), PsdWriter.write(source.widthPx, source.heightPx, layers, source.groups))
	}

	fun eyedWithRenamedEyeWhitesPsd(temp: Path, fileName: String): Path {
		val eyed = Characters.eyed().source
		val layers = eyed.layers.map { layer ->
			if (layer.name in setOf("white_r", "white_l")) object : SourceLayer by layer { override val name = "eyewhite" } else layer
		}
		return Files.write(temp.resolve(fileName), PsdWriter.write(eyed.widthPx, eyed.heightPx, layers, eyed.groups))
	}

	fun glowPsd(temp: Path, width: Int, height: Int, withOpaqueRightStrip: Boolean): Path {
		val figure = Characters.figure().source
		val rgba = if (withOpaqueRightStrip) {
			ByteArray(width * height * 4) { if (it % 4 != 3) 90 else if (it / 4 % width > 100) -1 else 20 }
		} else {
			ByteArray(width * height * 4) { if (it % 4 == 3) 20 else 90 }
		}
		val glow = WorkspaceSourceLayer(
			LayerId("glow"), "glow", "", SourceLayerKind.Raster, true, 9, LayerBounds(10, 300, width, height), 1f,
			false, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(width, height, rgba), null, null, false,
		)
		val psd = PsdWriter.write(figure.widthPx, figure.heightPx, figure.layers + glow, figure.groups)
		return Files.write(temp.resolve("glow.psd"), psd)
	}

	fun planFor(vararg centers: Pair<Float, Float>): MeshComponentSplit.Plan {
		val width = centers.size
		val rgba = ByteArray(width * 4) { index -> if (index % 4 == 3) (-1).toByte() else 0 }
		val source = WorkspaceSourceLayer(
			id = LayerId("layer"),
			name = "layer",
			groupPath = "",
			kind = SourceLayerKind.Raster,
			visible = true,
			order = 0,
			bounds = LayerBounds(0, 0, width, 1),
			opacity = 1f,
			clipped = false,
			blend = LayerBlend.Normal,
			channelMask = ChannelMask.ALL,
			raster = LayerRaster(width, 1, rgba),
			sourceAssetId = null,
			sourceSpatialReferenceId = null,
			derived = false,
		)
		return MeshComponentSplit.Plan(centers.map { (x, y) -> MeshComponentSplit.Component(x, y) }, IntArray(width) { it }, source)
	}

	fun planAt(offsetX: Int, vararg xs: Int): MeshComponentSplit.Plan {
		val width = (xs.maxOrNull() ?: 0) + 2
		val rgba = ByteArray(width * 4)
		val owners = IntArray(width)
		xs.forEachIndexed { idx, x -> rgba[x * 4 + 3] = (-1).toByte(); owners[x] = idx }
		val source = WorkspaceSourceLayer(
			id = LayerId("lash"), name = "lash", groupPath = "", kind = SourceLayerKind.Raster,
			visible = true, order = 0, bounds = LayerBounds(offsetX, 0, width, 1), opacity = 1f,
			clipped = false, blend = LayerBlend.Normal, channelMask = ChannelMask.ALL,
			raster = LayerRaster(width, 1, rgba), sourceAssetId = null, sourceSpatialReferenceId = null, derived = false,
		)
		return MeshComponentSplit.Plan(xs.map { x -> MeshComponentSplit.Component(x + 0.5f, 0.5f) }, owners, source)
	}

	fun makeQuadLayer(id: String, order: Int, left: Float, top: Float, w: Int, h: Int, opaque: (Int, Int) -> Boolean): MeshGuideLayerGeometry {
		val rgba = ByteArray(w * h * 4)
		for (y in 0 until h) for (x in 0 until w) if (opaque(x, y)) {
			val o = (y * w + x) * 4
			rgba[o] = 200.toByte(); rgba[o + 1] = 200.toByte(); rgba[o + 2] = 200.toByte(); rgba[o + 3] = 255.toByte()
		}
		val right = left + w; val bottom = top + h
		return MeshGuideLayerGeometry(
			layerId = id, name = id, groupPath = "", bounds = Bounds(left, top, right, bottom),
			renderOrder = order, vertexCount = 4, boundaryVertexCount = 4, interiorVertexCount = 0,
			triangleCount = 2, overridden = false, visible = true,
			canvasCoords = floatArrayOf(left, top, right, top, right, bottom, left, bottom),
			triangleIndices = intArrayOf(0, 1, 2, 0, 2, 3), raster = LayerRaster(w, h, rgba),
			rasterLeft = left, rasterTop = top, rasterWidth = w.toFloat(), rasterHeight = h.toFloat(),
			boundaryVertices = FloatArray(0), structureVertices = FloatArray(0), fillVertices = FloatArray(0),
			boundaryEdges = FloatArray(0), structureEdges = FloatArray(0), fillEdges = FloatArray(0),
		)
	}

	suspend fun withMutedModeGuide(temp: Path, path: Path, test: suspend (PsdGuideState) -> Unit) {
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				vm.setStateForTest(
					vm.state.value.copy(
						atlasSize = 512,
						mutedPrompts = (vm.state.value.mutedPrompts - AppPrompt.PSD_IMPORT_GUIDE -
							AppPrompt.PSD_GUIDE_STEP_SPLIT - AppPrompt.PSD_GUIDE_STEP_MESH -
							AppPrompt.PSD_GUIDE_STEP_BINDING -
							AppPrompt.PSD_GUIDE_STEP_PRESET - AppPrompt.PSD_GUIDE_STEP_FACE -
							AppPrompt.MESH_SPLITS_ON_IMPORT) + AppPrompt.PSD_GUIDE_MODE_STEP,
					),
				)
				DesktopWorkspace(vm, temp.resolve("store-${System.nanoTime()}")).use { workspace ->
					vm.attachWorkspace(workspace)
					vm.openPsdGuide(path)
					settled(vm.psdGuide)
					test(vm.psdGuide)
				}
			}
		}
	}

	fun editor(temp: Path, body: suspend (PSD2LiveViewModel, DesktopWorkspace) -> Unit) = runBlocking<Unit> {
		val previousMode = AppSettings.psdImportMode
		AppSettings.psdImportMode = PsdImportMode.AUTO
		try {
			withContext(Dispatchers.Main) {
				PSD2LiveViewModel().use { vm ->
					vm.setStateForTest(
						vm.state.value.copy(
							atlasSize = 512,
							exportCmo3 = false,
							exportMoc3 = true,
							mutedPrompts = vm.state.value.mutedPrompts - AppPrompt.PSD_IMPORT_GUIDE -
								AppPrompt.PSD_GUIDE_MODE_STEP - AppPrompt.PSD_GUIDE_STEP_SPLIT -
								AppPrompt.PSD_GUIDE_STEP_MESH - AppPrompt.PSD_GUIDE_STEP_BINDING -
								AppPrompt.PSD_GUIDE_STEP_PRESET -
								AppPrompt.PSD_GUIDE_STEP_FACE - AppPrompt.MESH_SPLITS_ON_IMPORT,
						),
					)
					DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
						vm.attachWorkspace(workspace)
						body(vm, workspace)
					}
				}
			}
		} finally {
			AppSettings.psdImportMode = previousMode
		}
	}

	suspend fun settled(guide: PsdGuideState) {
		withTimeout(30_000) { guide.awaitIdle() }
		assertNull(guide.error)
	}
}
