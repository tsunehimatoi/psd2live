/** Regression tests for GPU window rendering, compositing, redrawer attachment, and P2 render edge cases. */
package io.github.psd2live.render

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.host.GlfwComposeHost
import io.github.psd2live.ui.views.LiveHoleHolder
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RenderP2RegressionTest {
	private fun dummyRedrawer(): Any {
		val redrawerItf = Class.forName("org.jetbrains.skiko.redrawer.Redrawer")
		return Proxy.newProxyInstance(
			redrawerItf.classLoader,
			arrayOf(redrawerItf),
		) { _, method, _ ->
			when (method.returnType) {
				java.lang.Boolean.TYPE -> false
				java.lang.Long.TYPE -> 0L
				java.lang.Integer.TYPE -> 0
				else -> ""
			}
		}
	}

	private fun attachDummyRedrawer(layer: SkiaLayer, redrawer: Any) {
		val managerField = layer.javaClass.declaredFields.firstOrNull { it.type.simpleName.contains("RedrawerManager") }
		assertNotNull(managerField, "SkiaLayer.redrawerManager field must exist")
		managerField.isAccessible = true
		val manager = assertNotNull(managerField.get(layer))
		manager.javaClass.getDeclaredField("redrawer").apply {
			isAccessible = true
			set(manager, redrawer)
		}
	}

	private fun newValidOpenGlWindowGpu(): Triple<SkiaLayer, Any, WindowGpu> {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = dummyRedrawer()
		attachDummyRedrawer(layer, redrawer)
		// Cross-platform OpenGL binding owned by a distinct thread so isCurrent()/makeCurrent()
		// return false cleanly without invoking Windows-only WGL symbols on Linux/macOS.
		val gpu = WindowGpu(layer, redrawer, GlBinding.Glfw(1L, Thread("test-gl-owner")), Any(), contextField)
		assertTrue(gpu.valid())
		return Triple(layer, redrawer, gpu)
	}

	private fun activateTestCompositing(gpu: WindowGpu, compositor: WindowCompositor) {
		val activeField = WindowCompositor::class.java.getDeclaredField("active").apply { isAccessible = true }
		val compositorField = WindowGpu::class.java.getDeclaredField("compositor").apply { isAccessible = true }
		val compositedField = WindowGpu::class.java.getDeclaredField("_composited").apply { isAccessible = true }
		compositorField.set(gpu, compositor)
		@Suppress("UNCHECKED_CAST")
		(compositedField.get(gpu) as androidx.compose.runtime.MutableState<Boolean>).value = true
		activeField.setBoolean(compositor, true)
	}

	private fun readArgbGrid(surface: Surface, w: Int, h: Int): IntArray {
		val bitmap = Bitmap().apply { allocN32Pixels(w, h) }
		try {
			assertTrue(surface.readPixels(bitmap, 0, 0))
			val out = IntArray(w * h)
			for (y in 0 until h) {
				for (x in 0 until w) {
					out[y * w + x] = bitmap.getColor(x, y)
				}
			}
			return out
		} finally {
			bitmap.close()
		}
	}

	@Test
	fun p2_17_glfwExternalHostStaysOpenUntilUnregisterCompletes() {
		val openFlag = AtomicBoolean(true)
		val focusedFlag = AtomicBoolean(true)
		val redrawFlag = AtomicBoolean(false)
		var openQueriesDuringDispose = 0
		var openValueSeenByDispose: Boolean? = null

		val rawHost = GlfwComposeHost.createExternalHost(
			openFlag = openFlag,
			focusedFlag = focusedFlag,
			redrawFlag = redrawFlag,
			getScale = { 1.5f },
			getRefreshHz = { 120 },
			getDirectContext = { null },
			postEmptyEvent = {},
		)
		val observingHost = object : ExternalWindowHost by rawHost {
			override fun isOpen(): Boolean {
				val v = rawHost.isOpen()
				openQueriesDuringDispose++
				openValueSeenByDispose = v
				return v
			}

			override fun directContext(): DirectContext? = rawHost.directContext()
		}
		val gpu = WindowGpu.createForGlfw(
			windowHandle = 1234L,
			ownerThread = Thread.currentThread(),
			host = observingHost,
		)
		assertTrue(rawHost.isOpen(), "GLFW ExternalWindowHost must report open while GL context is alive")
		SkiaGpu.registerExternalPrimary(gpu)
		try {
			openQueriesDuringDispose = 0
			openValueSeenByDispose = null
			// Mirror Session.close(): unregisterExternalPrimary runs BEFORE openFlag.set(false).
			SkiaGpu.unregisterExternalPrimary(gpu)
			assertTrue(openQueriesDuringDispose > 0, "WindowGpu.dispose must query ExternalWindowHost.isOpen()")
			assertEquals(
				true,
				openValueSeenByDispose,
				"ExternalWindowHost.isOpen() must still report true during unregisterExternalPrimary teardown",
			)
		} finally {
			openFlag.set(false)
		}
		assertFalse(rawHost.isOpen(), "ExternalWindowHost.isOpen() must report false after openFlag is cleared")
	}

	@Test
	fun p2_18_incrementalLayerClearsEmptyDirtyMemberAndPreservesFractionalDpiNeighbors() {
		val (_, _, gpu) = newValidOpenGlWindowGpu()
		val compositor = WindowCompositor(gpu, SkikoRenderDelegate { _, _, _, _ -> })
		compositor.ringSurfaceAllocatorForTest = { w, h, _, _ -> Surface.makeRasterN32Premul(w, h) }
		val paint = Paint().apply { isAntiAlias = false }
		try {
			// Part A: dirty member becoming empty must clear stale pixels from reused 3-slot ring surfaces.
			val w = 80
			val h = 60
			var rowBColor = 0xFFFF0000.toInt()
			var rowBEmpty = false
			var rowBDirty = false
			val viewA = CompositedView(
				left = 0f,
				top = 0f,
				width = 80f,
				height = 30f,
				layer = "inc_empty",
				incrementalDirty = true,
				stale = { false },
				paint = { c, _ ->
					paint.color = 0xFF0000FF.toInt()
					c.drawRect(Rect.makeWH(80f, 30f), paint)
				},
			)
			val viewB = CompositedView(
				left = 0f,
				top = 30f,
				width = 80f,
				height = 30f,
				layer = "inc_empty",
				incrementalDirty = true,
				stale = { rowBDirty.also { rowBDirty = false } },
				isEmpty = { rowBEmpty },
				paint = { c, _ ->
					paint.color = rowBColor
					c.drawRect(Rect.makeWH(80f, 30f), paint)
				},
			)
			val emptyMembers = linkedMapOf("a" to viewA, "b" to viewB).entries.toList()
			Surface.makeRasterN32Premul(w, h).use { outSurface ->
				// Populate all 3 ring slots with non-zero pixels for rowB.
				for (color in intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFFFFFF00.toInt())) {
					rowBColor = color
					rowBDirty = true
					outSurface.canvas.clear(0)
					assertTrue(compositor.paintIncrementalLayer("inc_empty", emptyMembers, 0f, 0f, 0f, 0f, w, h, outSurface.canvas, null))
				}
				// Now rowB becomes empty and dirty on the 4th frame (reusing slot 0 which previously held red!).
				rowBEmpty = true
				rowBDirty = true
				outSurface.canvas.clear(0)
				assertTrue(compositor.paintIncrementalLayer("inc_empty", emptyMembers, 0f, 0f, 0f, 0f, w, h, outSurface.canvas, null))

				val pixels = readArgbGrid(outSurface, w, h)
				// Row A (y in 0..29) must still be solid blue.
				assertEquals(0xFF0000FF.toInt(), pixels[15 * w + 40])
				// Every pixel in Row B (y in 30..59) must be fully cleared to 0 (no stale red/green/yellow pixels!).
				for (y in 30 until 60) {
					for (x in 0 until w) {
						assertEquals(0, pixels[y * w + x], "Stale pixel leaked at ($x, $y) after dirty member became empty")
					}
				}
			}

			// Part B: fractional 125% DPI adjacent stacked rows (28.75px height) must not erase 1px of clean neighbors.
			val rowH = 28.75f
			val fracW = 100
			val fracH = 115
			val rowColors = intArrayOf(
				0xFFE53935.toInt(),
				0xFF43A047.toInt(),
				0xFF1E88E5.toInt(),
				0xFFFDD835.toInt(),
			)
			val dirtyFlags = BooleanArray(4)
			val fracMembers = (0 until 4).map { idx ->
				val v = CompositedView(
					left = 0f,
					top = idx * rowH,
					width = fracW.toFloat(),
					height = rowH,
					layer = "inc_frac",
					incrementalDirty = true,
					clip = false,
					stale = { dirtyFlags[idx].also { dirtyFlags[idx] = false } },
					paint = { c, _ ->
						paint.color = rowColors[idx]
						// Match SkiaParameterPainters: draws ceil(width) x ceil(height) rect.
						c.drawRect(Rect.makeWH(fracW.toFloat(), kotlin.math.ceil(rowH)), paint)
					},
				)
				java.util.AbstractMap.SimpleImmutableEntry("row:$idx", v)
			}
			val incOut = Surface.makeRasterN32Premul(fracW, fracH)
			val refOut = Surface.makeRasterN32Premul(fracW, fracH)
			val refCompositor = WindowCompositor(gpu, SkikoRenderDelegate { _, _, _, _ -> })
			refCompositor.ringSurfaceAllocatorForTest = { sw, sh, _, _ -> Surface.makeRasterN32Premul(sw, sh) }
			try {
				// Frame 1: full rebuild.
				assertTrue(compositor.paintIncrementalLayer("inc_frac", fracMembers, 0f, 0f, 0f, 0f, fracW, fracH, incOut.canvas, null))

				// Frame 2: only Row 1 (28.75..57.50 -> snapped [29, 58)) changes to cyan; Rows 0, 2, 3 are clean!
				rowColors[1] = 0xFF00ACC1.toInt()
				dirtyFlags[1] = true
				incOut.canvas.clear(0)
				assertTrue(compositor.paintIncrementalLayer("inc_frac", fracMembers, 0f, 0f, 0f, 0f, fracW, fracH, incOut.canvas, null))

				// Fresh full rebuild reference with the updated color.
				assertTrue(refCompositor.paintIncrementalLayer("inc_frac_ref", fracMembers, 0f, 0f, 0f, 0f, fracW, fracH, refOut.canvas, null))

				val incPixels = readArgbGrid(incOut, fracW, fracH)
				val refPixels = readArgbGrid(refOut, fracW, fracH)
				// Verify seam rows: y=28 belongs to clean Row 0 (red), y=29..57 belong to dirty Row 1 (cyan), y=58 belongs to clean Row 2 (blue).
				assertEquals(rowColors[0], incPixels[28 * fracW + 50], "Row 0 bottom pixel (y=28) must NOT be erased by dirty Row 1")
				assertEquals(rowColors[1], incPixels[29 * fracW + 50], "Row 1 top pixel (y=29) must be repainted cyan")
				assertEquals(rowColors[1], incPixels[57 * fracW + 50], "Row 1 bottom pixel (y=57) must be repainted cyan")
				assertEquals(rowColors[2], incPixels[58 * fracW + 50], "Row 2 top pixel (y=58) must NOT be erased by dirty Row 1")
				assertTrue(
					incPixels.contentEquals(refPixels),
					"Incremental fractional-DPI repaint must match full rebuild bit-for-bit across all $fracW x $fracH pixels",
				)
			} finally {
				refCompositor.close()
				incOut.close()
				refOut.close()
			}
		} finally {
			paint.close()
			compositor.close()
			gpu.dispose()
		}
	}

	@Test
	fun p2_19_shelfAtlasBatchesSnapshotsAndIdleWindowTurnsRetireShelfAndThumbnailSnapshots() {
		val (_, _, gpu) = newValidOpenGlWindowGpu()
		val paint = Paint().apply { color = 0xFF4F8FF7.toInt() }
		try {
			val atlas = SkiaShelfAtlasRegistry.forWindow(gpu, "p2_19_test_tracks", pageWidth = 512, pageHeight = 256, maxPages = 2)
			SkiaShelfAtlasRegistry.beginRenderTurn(gpu, skia = null, frameId = 1L)

			// 12 misses in frame 1 must batch onto the mutable page with ZERO snapshots until end-of-frame flush.
			for (i in 0 until 12) {
				assertTrue(atlas.ensureBaked(null, "track:$i", 120, 24) { c ->
					c.drawRect(Rect.makeWH(120f, 24f), paint)
				})
				assertNull(atlas.peek("track:$i"), "Unflushed entry must not be peeked before flushSnapshots()")
			}
			assertEquals(0L, atlas.snapshotCount.get(), "No makeImageSnapshot() may run per-widget during ensureBaked")
			assertEquals(0, atlas.retiredCountForTest())

			// Single end-of-frame flush takes exactly 1 snapshot for all 12 widgets.
			SkiaShelfAtlasRegistry.flushDirtySnapshots(gpu)
			assertEquals(1L, atlas.snapshotCount.get())
			assertEquals(0, atlas.retiredCountForTest())
			for (i in 0 until 12) {
				assertNotNull(atlas.peek("track:$i"), "Flushed entry track:$i must hit")
			}

			// Frame 2: 6 more misses on the same page. Old entries still hit frame-1 snapshot; new entries stay null until flush.
			SkiaShelfAtlasRegistry.beginRenderTurn(gpu, skia = null, frameId = 2L)
			for (i in 12 until 18) {
				assertTrue(atlas.ensureBaked(null, "track:$i", 120, 24) { c ->
					c.drawRect(Rect.makeWH(120f, 24f), paint)
				})
				assertNull(atlas.peek("track:$i"), "Newly baked entry must not sample stale previous-frame snapshot")
			}
			assertNotNull(atlas.peek("track:0"), "Previously flushed entry must remain valid while new misses batch")
			assertEquals(1L, atlas.snapshotCount.get(), "Batching 6 misses in frame 2 must take 0 mid-frame COW snapshots")

			SkiaShelfAtlasRegistry.flushDirtySnapshots(gpu)
			assertEquals(2L, atlas.snapshotCount.get(), "Frame 2 end-of-frame flush must take exactly 1 snapshot")
			assertEquals(1, atlas.retiredCountForTest(), "Frame-1 snapshot must now be queued for retirement")

			// Idle window render turns (no painter calls!) must advance retirement and drop retiredCount to 0.
			for (frame in 3L..7L) {
				SkiaShelfAtlasRegistry.beginRenderTurn(gpu, skia = null, frameId = frame)
			}
			assertEquals(0, atlas.retiredCountForTest(), "Idle window render turns must release retired SkiaShelfAtlas snapshots")

			// GpuThumbnailAtlas idle retirement on window render turns (without drainBatch).
			val published = ConcurrentHashMap<GpuThumbKey, GpuThumbSlot>()
			val thumbSurface = Surface.makeRasterN32Premul(32, 32)
			val liveSnap = thumbSurface.makeImageSnapshot()
			val retiredSnap = thumbSurface.makeImageSnapshot()
			val key = GpuThumbKey(1, "p2_19_page", "mesh_0", 77L, 0)
			val thumbAtlas = gpu.resources.service(GpuThumbnailService.serviceKey) {
				GpuThumbnailService.GpuThumbnailAtlas(gpu.resources, published).apply {
					addPageForTest(thumbSurface, liveSnap, retiredSnap, key)
				}
			}
			assertEquals(1, thumbAtlas.retiredCountForTest())
			assertFalse(retiredSnap.isClosed)

			// Calling twice with the same frameId must only advance 1 turn (no premature close).
			GpuThumbnailService.onWindowRenderTurn(gpu, 100L)
			GpuThumbnailService.onWindowRenderTurn(gpu, 100L)
			assertEquals(1, thumbAtlas.retiredCountForTest())
			assertFalse(retiredSnap.isClosed)

			// 3 more distinct idle window render turns reach RETIRE_DELAY_TURNS (4) and close retiredSnap.
			GpuThumbnailService.onWindowRenderTurn(gpu, 101L)
			GpuThumbnailService.onWindowRenderTurn(gpu, 102L)
			GpuThumbnailService.onWindowRenderTurn(gpu, 103L)
			assertEquals(0, thumbAtlas.retiredCountForTest(), "Idle window render turns must drain GpuThumbnailAtlas retired snapshots")
			assertTrue(retiredSnap.isClosed, "Retired thumbnail snapshot must be closed once RETIRE_DELAY_TURNS elapse")
			assertFalse(liveSnap.isClosed, "Active thumbnail snapshot must remain open")
			thumbAtlas.close()
		} finally {
			paint.close()
			gpu.dispose()
		}
	}

	@Test
	fun p2_20_nativeCanvasSweepsCanvasSceneRastersAndRollsBackAcquireOnThrow() {
		// Pure-JVM unit verification (always runs, even under -Ppsd2live.fastRuntime=true):
		// 1. Raster sweep frees dropped RasterTexture entries while retaining active ones.
		val rgbaA = ByteArray(4 * 4 * 4) { 0xFF.toByte() }
		val rgbaB = ByteArray(4 * 4 * 4) { 0x7F.toByte() }
		val rasters = IdentityHashMap<ByteArray, Int>().apply {
			put(rgbaA, 11)
			put(rgbaB, 22)
		}
		val freedRasters = ArrayList<Int>()
		val drawn = Collections.newSetFromMap(IdentityHashMap<ByteArray, Boolean>()).apply { add(rgbaB) }
		NativeCanvasRenderer.sweepUnusedRasters(rasters, drawn) { freedRasters.add(it) }
		assertEquals(listOf(11), freedRasters, "Dropped RasterTexture must be freed")
		assertEquals(1, rasters.size)
		assertEquals(22, rasters[rgbaB])
		drawn.clear()
		NativeCanvasRenderer.sweepUnusedRasters(rasters, drawn) { freedRasters.add(it) }
		assertEquals(listOf(11, 22), freedRasters, "All unused RasterTextures must be freed")
		assertEquals(0, rasters.size)

		// 2. Page acquire/release rollback on mid-loop throw leaves zero leaked refcounts or GPU textures.
		val pagePrev = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
		val pageGood = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
		val pageFail = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
		val nextTexId = AtomicInteger(100)
		val freed = ArrayList<Int>()
		val registry = SharedPageTextureRegistry(
			uploadFn = { img, _, _ ->
				if (img === pageFail) throw IllegalStateException("Simulated OOM upload failure")
				nextTexId.incrementAndGet()
			},
			freeFn = { id -> freed.add(id) },
		)
		try {
			NativeCanvasRenderer.acquireAndReleasePages(registry, emptyList(), listOf(pagePrev), mipmaps = true, filtering = TextureFiltering.TRILINEAR)
			val prevId = registry.lookup(pagePrev)
			assertEquals(1, registry.size)
			assertTrue(prevId != 0)

			assertFailsWith<IllegalStateException> {
				NativeCanvasRenderer.acquireAndReleasePages(
					registry,
					listOf(pagePrev),
					listOf(pagePrev, pageGood, pageFail),
					mipmaps = true,
					filtering = TextureFiltering.TRILINEAR,
				)
			}
			assertEquals(1, registry.size, "Mid-loop throw must roll back earlier acquired pages")
			assertEquals(0, registry.lookup(pageGood), "Rolled-back pageGood must be released")
			assertEquals(prevId, registry.lookup(pagePrev), "Previously held pagePrev must remain intact")
			assertEquals(1, freed.size, "Rolled-back pageGood GPU texture must be freed")
			registry.release(pagePrev, defer = false)
			assertEquals(0, registry.size)
		} finally {
			registry.close()
		}

		// End-to-end native software GPU verification when p2l_runtime native library is present.
		val runtime = P2lRuntime.load()?.takeIf { it.gpuSupported } ?: return
		runtime.createSoftwareGpu().use { swGpu ->
			NativeCanvasRenderer(swGpu, mipmaps = false).use { renderer ->
				val rgba1 = ByteArray(4 * 4 * 4) { 0xFF.toByte() }
				val rgba2 = ByteArray(4 * 4 * 4) { 0x7F.toByte() }
				val vp = CanvasViewport(1.0, 0.0, 0.0, 16f, 16f)
				val emptyRig = RenderRigSnapshot(emptyList(), emptyList())
				val emptyGeo = RigDeformedGeometry(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())

				fun canvasSceneWith(vararg items: ByteArray) = CanvasScene(
					width = 16,
					height = 16,
					viewport = vp,
					rig = emptyRig,
					geometry = emptyGeo,
					draws = emptyList(),
					overlay = OverlayScene(
						items.map { bytes ->
							TextureQuad(
								texture = RasterTexture(4, 4, bytes),
								x0 = 0f,
								y0 = 0f,
								x1 = 4f,
								y1 = 4f,
							)
						},
					),
				)

				renderer.render("canvas:raster", canvasSceneWith(rgba1, rgba2)).close()
				assertEquals(2, renderer.rasterTextureCountForTest("canvas:raster"))

				renderer.render("canvas:raster", canvasSceneWith(rgba2)).close()
				assertEquals(1, renderer.rasterTextureCountForTest("canvas:raster"), "Dropped CanvasScene RasterTexture must be swept")

				renderer.render("canvas:raster", canvasSceneWith()).close()
				assertEquals(0, renderer.rasterTextureCountForTest("canvas:raster"), "All unused CanvasScene RasterTextures must be swept")
			}

			val freedNative = ArrayList<Int>()
			val nativeRegistry = SharedPageTextureRegistry(
				uploadFn = { img, _, _ ->
					if (img === pageFail) throw IllegalStateException("Simulated OOM upload failure")
					nextTexId.incrementAndGet()
				},
				freeFn = { id -> freedNative.add(id) },
			)
			try {
				NativeCanvasRenderer(swGpu, mipmaps = false, sharedTextures = nativeRegistry).use { renderer ->
					val vp = CanvasViewport(1.0, 0.0, 0.0, 16f, 16f)
					val emptyGeo = RigDeformedGeometry(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())
					fun sceneWithPages(pages: List<BufferedImage>) = CanvasScene(
						width = 16,
						height = 16,
						viewport = vp,
						rig = RenderRigSnapshot(pages, emptyList()),
						geometry = emptyGeo,
						draws = emptyList(),
					)
					renderer.render("canvas:rollback", sceneWithPages(listOf(pagePrev))).close()
					val prevId = nativeRegistry.lookup(pagePrev)
					assertFailsWith<IllegalStateException> {
						renderer.render("canvas:rollback", sceneWithPages(listOf(pagePrev, pageGood, pageFail)))
					}
					assertEquals(1, nativeRegistry.size)
					assertEquals(0, nativeRegistry.lookup(pageGood))
					assertEquals(prevId, nativeRegistry.lookup(pagePrev))
					assertEquals(1, freedNative.size)
				}
				assertEquals(0, nativeRegistry.size)

				freedNative.clear()
				NativeP2lrtRenderer(swGpu, sharedTextures = nativeRegistry).use { p2lrt ->
					p2lrt.setPages(listOf(pagePrev))
					val prevId = nativeRegistry.lookup(pagePrev)
					assertFailsWith<IllegalStateException> {
						p2lrt.setPages(listOf(pagePrev, pageGood, pageFail))
					}
					assertEquals(1, nativeRegistry.size)
					assertEquals(0, nativeRegistry.lookup(pageGood))
					assertEquals(prevId, nativeRegistry.lookup(pagePrev))
					assertEquals(1, freedNative.size)
				}
				assertEquals(0, nativeRegistry.size)
			} finally {
				nativeRegistry.close()
			}
		}
	}

	@Test
	fun p2_21_multisampledWindowRenderDoesNotCloseSurfacesOffContext() {
		val prevOptions = GraphicsSettings.current
		val (_, _, gpu) = newValidOpenGlWindowGpu()
		assertFalse(gpu.isCurrentContext(), "Test OpenGL context must not be current on this thread")
		val multisampled = MultisampledWindow(gpu)
		val surface = Surface.makeRasterN32Premul(32, 32)
		val outSurface = Surface.makeRasterN32Premul(32, 32)
		try {
			val surfacesField = MultisampledWindow::class.java.getDeclaredField("surfaces").apply { isAccessible = true }
			@Suppress("UNCHECKED_CAST")
			val slots = surfacesField.get(multisampled) as Array<Surface?>
			slots[0] = surface

			val retainedBefore = DeadContextRetainer.sizeForTests()
			// Case 1: zero dimensions while !isCurrentContext() must NOT call surface.close().
			assertFalse(multisampled.render(outSurface.canvas, 0, 0) {})
			assertFalse(surface.isClosed, "MultisampledWindow.render must not close GL surfaces when context is not current (0x0)")
			assertEquals(retainedBefore, DeadContextRetainer.sizeForTests())

			// Case 2: samples <= 1 while !isCurrentContext() must NOT call surface.close().
			GraphicsSettings.update(prevOptions.copy(windowAntialiasing = WindowAntialiasing.COVERAGE))
			assertFalse(multisampled.render(outSurface.canvas, 32, 32) {})
			assertFalse(surface.isClosed, "MultisampledWindow.render must not close GL surfaces when context is not current (samples<=1)")
			assertEquals(retainedBefore, DeadContextRetainer.sizeForTests())
		} finally {
			multisampled.close(releaseGpuResources = true)
			outSurface.close()
			GraphicsSettings.update(prevOptions)
			gpu.dispose()
		}
	}

	@Test
	fun p2_23_liveHoleScrollInsideFixedClipBoundsMarksIncrementalMemberStaleAndRepaints() = onEdt {
		val (_, _, gpu) = newValidOpenGlWindowGpu()
		val compositor = WindowCompositor(gpu, SkikoRenderDelegate { _, _, _, _ -> })
		compositor.ringSurfaceAllocatorForTest = { w, h, _, _ -> Surface.makeRasterN32Premul(w, h) }
		val enabled = mutableStateOf(true)
		val fallback = mutableStateOf<DrawScope.() -> Unit>({})
		val userStale = mutableStateOf<(() -> Boolean)?>( { false } )
		val paintedOffsets = ArrayList<Float>()
		val paint = Paint().apply { isAntiAlias = false }
		val skiaDraw = mutableStateOf<(Canvas, Float, Float, Float, Float) -> Unit>({ canvas, _, _, _, _ ->
			// Capture effective vertical scroll translation via localToDeviceAsMatrix33.mat[5] (translateY).
			val ty = canvas.localToDeviceAsMatrix33.mat[5]
			paintedOffsets.add(ty)
			paint.color = 0xFF22AA88.toInt()
			canvas.drawRect(Rect.makeWH(100f, 200f), paint)
		})
		val padHolder = LiveHoleHolder(
			gpu = gpu,
			viewId = "params:pad2d",
			order = 0,
			clear = true,
			abovePicture = false,
			enabled = enabled,
			onFallbackDraw = fallback,
			onSkiaDraw = skiaDraw,
			layer = "params",
			staleCheck = userStale,
			skipClipWhenUnclipped = true,
			incrementalDirty = true,
		)
		val drawScope = CanvasDrawScope()
		val recorder = PictureRecorder()
		val outSurface = Surface.makeRasterN32Premul(100, 100)
		try {
			activateTestCompositing(gpu, compositor)

			// Tall 200px pad scrolled inside a fixed 100px viewport: clipTop=100, clipHeight=100, unclippedY=80.
			padHolder.updatePositionedBounds(
				isAttached = true,
				posX = 0f,
				posY = 80f,
				boundsLeft = 0f,
				boundsTop = 100f,
				boundsWidth = 100f,
				boundsHeight = 100f,
				nodeWidth = 100f,
				nodeHeight = 200f,
			)
			val rec = recorder.beginRecording(Rect.makeWH(100f, 100f))
			drawScope.draw(Density(1f, 1f), LayoutDirection.Ltr, rec.asComposeCanvas(), Size(100f, 100f), padHolder.composeDraw)
			recorder.finishRecordingAsPicture().close()
			Snapshot.sendApplyNotifications()

			// Add a clean sibling on the same incrementalDirty layer so partial-dirty path is exercised.
			val sibling = CompositedView(
				left = 0f,
				top = 0f,
				width = 100f,
				height = 100f,
				layer = "params",
				incrementalDirty = true,
				stale = { false },
				paint = { c, _ ->
					paint.color = 0xFF334455.toInt()
					c.drawRect(Rect.makeWH(100f, 100f), paint)
				},
			)
			compositor.show("params:sibling", sibling)

			fun renderIncremental(): List<Map.Entry<String, CompositedView>> {
				val padView = assertNotNull(compositor.viewForTest("params:pad2d"))
				val members = linkedMapOf("params:sibling" to sibling, "params:pad2d" to padView).entries.toList()
				assertTrue(compositor.paintIncrementalLayer("params", members, 0f, 0f, 0f, 0f, 100, 200, outSurface.canvas, null))
				return members
			}

			// Frame 1: initial full rebuild paints pad at dy = 80 - 100 = -20 (plus rect.top = 100 -> matrix ty = 80).
			renderIncremental()
			assertEquals(1, paintedOffsets.size)
			assertEquals(80f, paintedOffsets.last(), 0.01f)

			// Frame 2: steady state -> not stale, zero repaints.
			assertFalse(assertNotNull(compositor.viewForTest("params:pad2d")).stale())
			renderIncremental()
			assertEquals(1, paintedOffsets.size)

			// Frame 3: scroll unclippedY from 80 -> 45 while clipBounds (0, 100, 100, 100) stay IDENTICAL!
			val dirtySnapshots = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
			val observer = Snapshot.registerApplyObserver { changed, _ ->
				synchronized(dirtySnapshots) { dirtySnapshots.addAll(changed) }
			}
			try {
				padHolder.updatePositionedBounds(
					isAttached = true,
					posX = 0f,
					posY = 45f,
					boundsLeft = 0f,
					boundsTop = 100f,
					boundsWidth = 100f,
					boundsHeight = 100f,
					nodeWidth = 100f,
					nodeHeight = 200f,
				)
				Snapshot.sendApplyNotifications()
				assertEquals(0, dirtySnapshots.size, "Scrolling clipped LiveHoleHolder must mutate zero Compose snapshots")
			} finally {
				observer.dispose()
			}

			val scrolledView = assertNotNull(compositor.viewForTest("params:pad2d"))
			assertTrue(scrolledView.stale(), "Changing unclippedY inside fixed clipBounds must mark incrementalDirty member stale")
			renderIncremental()
			assertEquals(2, paintedOffsets.size, "Scrolled 2D pad must repaint in incrementalDirty layer")
			assertEquals(45f, paintedOffsets.last(), 0.01f, "Repainted pad must apply updated unclippedY scroll offset")

			// Frame 4: settled again -> not stale, zero extra repaints.
			assertFalse(scrolledView.stale())
			renderIncremental()
			assertEquals(2, paintedOffsets.size)
		} finally {
			padHolder.dispose()
			outSurface.close()
			recorder.close()
			paint.close()
			compositor.close()
			gpu.dispose()
		}
	}
}
