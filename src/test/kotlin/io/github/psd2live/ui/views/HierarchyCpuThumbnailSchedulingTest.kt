/** Verifies that the hierarchy painter neither loses nor miskeys a CPU thumbnail, whenever its render finishes. */
package io.github.psd2live.ui.views

import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.CubismRuntimeBundle
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.RigAnchors
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.render.SkiaShelfAtlas
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.ui.components.ArtMeshThumbnailCache
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.util.UiThreadDispatch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.skia.Surface
import java.awt.image.BufferedImage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class HierarchyCpuThumbnailSchedulingTest {
	private val testThread = Thread.currentThread()
	private val previousHost = UiThreadDispatch.active()
	private val steps = StepDispatcher()
	private val painter = HierarchySkiaPainter(steps)
	private val atlas = SkiaShelfAtlas(pageWidth = 1024, pageHeight = 512, maxPages = 1)
	private val surface = Surface.makeRasterN32Premul(320, 64)
	private val drawable = quadDrawable()
	private val model = previewModel(drawable)

	@BeforeTest
	fun setUp() {
		ArtMeshThumbnailCache.clearForTesting()
		// Runs the painter's callbacks inside post(), so a repaint comes at the earliest moment it can.
		UiThreadDispatch.install(object : UiThreadDispatch.Host {
			override fun isUiThread() = Thread.currentThread() === testThread || SwingUtilities.isEventDispatchThread()
			override fun post(action: () -> Unit) {
				if (Thread.currentThread() === testThread) action() else SwingUtilities.invokeLater(action)
			}
		})
	}

	@AfterTest
	fun tearDown() {
		UiThreadDispatch.install(previousHost)
		painter.close()
		atlas.close(releaseGpuResources = true)
		surface.close()
		ArtMeshThumbnailCache.clearForTesting()
	}

	@Test
	fun renderFinishingDuringTheDrawKeepsThePlaceholderKey() {
		var callbacks = 0
		draw { callbacks++ }
		steps.runUntil { callbacks == 1 }
		assertEquals(1L, atlas.bakeCount.get())

		ArtMeshThumbnailCache.clearForTesting()
		steps.onDispatch = { steps.runUntil { callbacks == 2 } }
		draw { callbacks++ }
		assertEquals(2, callbacks, "The render must have finished before drawViewport returned")
		assertEquals(1L, atlas.bakeCount.get(), "A thumbnail that was missing when the row was looked up must use the placeholder strip")

		draw { callbacks++ }
		assertEquals(2L, atlas.bakeCount.get(), "The next draw must bake the row with the finished thumbnail")
		assertEquals(2, callbacks, "A finished thumbnail must not be rendered again")
	}

	@Test
	fun repaintFromTheReadyCallbackCanStartANewRender() {
		var callbacks = 0
		draw {
			callbacks++
			ArtMeshThumbnailCache.clearForTesting()
			draw { callbacks++ }
		}
		steps.runUntil { callbacks == 2 }
	}

	private fun draw(onThumbBatchReady: () -> Unit) {
		val row = HierarchyDisplayRow.DrawableItem(
			key = "draw:${drawable.id.raw}",
			row = HierarchyFlatRow.DrawableRow(
				rowKey = "draw:${drawable.id.raw}",
				drawable = drawable,
				depth = 0,
				isLastChild = true,
				ancestorHasNextSibling = emptyList(),
				ancestorPathActive = emptyList(),
				hasSelectedSiblingBelow = false,
			),
		)
		painter.drawViewport(
			canvas = surface.canvas,
			width = 320f,
			height = 64f,
			density = 1f,
			fontScale = 1f,
			gpu = null,
			fillBackground = true,
			colors = ToolColors.Dark,
			displayModel = HierarchyDisplayModel(listOf(row), mapOf(drawable.id.raw to 0)),
			scrollOffsetPx = 0f,
			model = model,
			state = PSD2LiveState(),
			searchFilter = HierarchySearchFilter(
				active = false,
				query = "",
				matchedIds = emptySet(),
				visibleIds = emptySet(),
				expandIds = emptySet(),
			),
			selectedAncestorDeformerIds = emptySet(),
			selectedDescendantLabelByAncestor = emptyMap(),
			skeletonOwnerByDrawableId = emptyMap(),
			treeDragState = TreeDragState(),
			fileDrop = null,
			hoveredRowIndex = -1,
			hoveredSegmentId = null,
			thumbGen = 0,
			onThumbBatchReady = onThumbBatchReady,
			atlasOverride = atlas,
		)
	}

	/** Holds the painter's background work until the test thread runs it, so the test alone decides the order. */
	private inner class StepDispatcher : CoroutineDispatcher() {
		private val queue = LinkedBlockingQueue<Runnable>()

		/** Called once, on the test thread, right after the painter starts a render and before the draw goes on. */
		var onDispatch: (() -> Unit)? = null

		override fun dispatch(context: CoroutineContext, block: Runnable) {
			queue.add(block)
			if (Thread.currentThread() === testThread) onDispatch?.also { onDispatch = null }?.invoke()
		}

		fun runUntil(done: () -> Boolean) {
			while (!done()) {
				assertNotNull(queue.poll(10, TimeUnit.SECONDS), "The painter has no work left, and the callback never came").run()
			}
		}
	}

	private fun quadDrawable() = Drawable(
		id = DrawableId("quad"),
		name = "quad",
		parentDeformerId = null,
		blendMode = BlendMode.Normal,
		maskedBy = emptyList(),
		mesh = DrawableMesh(
			positions = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f),
			uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		),
		geometryGrid = null,
		drawOrder = 500f,
		opacity = 1f,
		isVisible = true,
		texturePage = 0,
	)

	private fun previewModel(drawable: Drawable): RigPreviewModel {
		val page = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB).apply {
			for (y in 0 until height) for (x in 0 until width) setRGB(x, y, 0xFFFF2020.toInt())
		}
		val puppet = PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = listOf(drawable),
			rootChildren = listOf(OrgChild.Drawable(drawable.id)),
			rootPartId = null,
			canvasWidth = 64f,
			canvasHeight = 64f,
		).withDerivedRenderRoot()
		val bounds = Bounds(0f, 0f, 64f, 64f)
		return RigPreviewModel(
			analysis = PipelineAnalysis(
				WorkspaceSourceArt(64, 64, emptyList(), emptyList()),
				emptyList(),
				RigAnchors(bounds, bounds, bounds, 32f, 32f, 32f, 48f, 48f, 56f),
				emptyList(),
				page,
			),
			atlas = PackedAtlas(listOf(AtlasPage(page)), emptyMap()),
			rig = BuiltRig(puppet, emptyMap(), emptyMap(), emptyMap(), 32f, 32f, 32f, 32f, emptyList()),
			config = PipelineConfig(),
			runtimeBundle = CubismRuntimeBundle.deferred { error("Not used in thumbnail scheduling tests") },
		)
	}
}
