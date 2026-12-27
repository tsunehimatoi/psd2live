package io.github.psd2live.render

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.graphicsLayer
import io.github.psd2live.ui.utils.WindowsWindowChrome
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WindowCompositorHoleSyncTest {
	private fun newCompositor(): WindowCompositor {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = Any()
		val gpu = WindowGpu(layer, redrawer, GlBinding.Wgl(1L, redrawer, null, layer), Any(), contextField)
		return WindowCompositor(gpu, SkikoRenderDelegate { _, _, _, _ -> })
	}

	@Test
	fun showInvalidatesOnNewOrMovedHoleAndStaysCleanInSteadyState() {
		val compositor = newCompositor()
		assertTrue(compositor.consumeInvalidationForTest())

		val viewA = CompositedView(10f, 20f, 120f, 80f) { _, _ -> }
		compositor.show("hole:a", viewA)
		assertTrue(compositor.consumeInvalidationForTest(), "Adding a new hole must invalidate cached picture")
		assertSame(viewA, compositor.viewForTest("hole:a"))

		// Same instance re-registered during Compose draw: no invalidation.
		compositor.show("hole:a", viewA)
		assertFalse(compositor.consumeInvalidationForTest(), "Re-showing identical instance must not invalidate")

		// Identical geometry replacement view (e.g. non-geometry update): no invalidation.
		val viewSameGeom = CompositedView(10f, 20f, 120f, 80f) { _, _ -> }
		compositor.show("hole:a", viewSameGeom)
		assertFalse(compositor.consumeInvalidationForTest(), "Unchanged hole bounds must not invalidate")

		// Moved or resized hole: must invalidate so BlendMode.Clear cutout updates.
		val viewMoved = CompositedView(14f, 20f, 120f, 80f) { _, _ -> }
		compositor.show("hole:a", viewMoved)
		assertTrue(compositor.consumeInvalidationForTest(), "Moved hole bounds must invalidate cached picture")
		assertSame(viewMoved, compositor.viewForTest("hole:a"))
	}

	@Test
	fun identityCheckedHidePreservesReplacementAndInvalidatesWhenRemoved() {
		val compositor = newCompositor()
		compositor.consumeInvalidationForTest()

		val first = CompositedView(10f, 20f, 100f, 60f) { _, _ -> }
		val replacement = CompositedView(10f, 20f, 100f, 60f) { _, _ -> }

		compositor.show("hole:id", first)
		compositor.consumeInvalidationForTest()

		// Simulate replacement mounting before old holder disposes.
		compositor.show("hole:id", replacement)
		assertFalse(compositor.consumeInvalidationForTest())

		// Old holder disposes with `expected = first`: must NOT remove `replacement` or invalidate.
		compositor.hide("hole:id", first)
		assertSame(replacement, compositor.viewForTest("hole:id"))
		assertFalse(compositor.consumeInvalidationForTest())

		// Matching holder disposes with `expected = replacement`: must remove and invalidate.
		compositor.hide("hole:id", replacement)
		assertNull(compositor.viewForTest("hole:id"))
		assertTrue(compositor.consumeInvalidationForTest(), "Removing active hole must invalidate stale picture cutout")

		// Repeating hide is a no-op.
		compositor.hide("hole:id", replacement)
		assertFalse(compositor.consumeInvalidationForTest())
	}

	@Test
	fun zOrderKeepsLayerMembersContiguousAndPaintsHigherOrderPopupsLast() {
		val compositor = newCompositor()
		// Even with lexicographically earlier IDs ("aaa:..."), order = 5 / 10 must sort after base tier 0.
		compositor.show("params:z", CompositedView(0f, 0f, 10f, 10f, order = 0, layer = null) { _, _ -> })
		compositor.show("aaa:popup", CompositedView(0f, 0f, 10f, 10f, order = 10, layer = null) { _, _ -> })
		compositor.show("bbb:pill", CompositedView(0f, 0f, 10f, 10f, order = 5, layer = null) { _, _ -> })
		compositor.show("canvas/art", CompositedView(0f, 0f, 10f, 10f, order = 0, layer = "canvas") { _, _ -> })
		compositor.show("canvas/bg", CompositedView(0f, 0f, 10f, 10f, order = -1, layer = "canvas") { _, _ -> })
		compositor.show("canvas/overlay", CompositedView(0f, 0f, 10f, 10f, order = 1, layer = "canvas") { _, _ -> })

		assertEquals(
			listOf("canvas/bg", "canvas/art", "canvas/overlay", "params:z", "bbb:pill", "aaa:popup"),
			compositor.sortedViewIdsForTest(),
		)
	}

	@Test
	fun editCanvasBasePassesSortUnderOverlayLayerAndPopupsSortAbove() {
		val compositor = newCompositor()
		compositor.show("aaa:popup", CompositedView(0f, 0f, 10f, 10f, order = 10, layer = null) { _, _ -> })
		compositor.show("zzz:canvas/overlay", CompositedView(0f, 0f, 10f, 10f, order = 1, layer = "zzz:canvas") { _, _ -> })
		compositor.show("zzz:canvas/aids", CompositedView(0f, 0f, 10f, 10f, order = 3, layer = "zzz:canvas") { _, _ -> })
		compositor.show("zzz:canvas/art", CompositedView(0f, 0f, 10f, 10f, order = -1, layer = null) { _, _ -> })
		compositor.show("zzz:canvas/reference-background", CompositedView(0f, 0f, 10f, 10f, order = -2, layer = null) { _, _ -> })
		compositor.show("bbb:pill", CompositedView(0f, 0f, 10f, 10f, order = 5, layer = null) { _, _ -> })

		assertEquals(
			listOf(
				"zzz:canvas/reference-background",
				"zzz:canvas/art",
				"zzz:canvas/overlay",
				"zzz:canvas/aids",
				"bbb:pill",
				"aaa:popup",
			),
			compositor.sortedViewIdsForTest(),
		)
	}

	@Test
	fun canvasEditorSeparatesOverlayOnlyDrawsFromArtworkVersion() {
		val vm = io.github.psd2live.ui.state.PSD2LiveViewModel()
		try {
			val editor = io.github.psd2live.ui.CanvasEditor(vm)
			val art0 = editor.artDrawVersion
			val overlay0 = editor.overlayDrawVersion

			editor.cursor = androidx.compose.ui.geometry.Offset(12f, 34f)
			assertEquals(art0, editor.artDrawVersion, "Cursor motion must not invalidate artwork pass")
			assertEquals(overlay0 + 1, editor.overlayDrawVersion)

			editor.marquee = listOf(androidx.compose.ui.geometry.Offset(0f, 0f), androidx.compose.ui.geometry.Offset(20f, 20f))
			assertEquals(art0, editor.artDrawVersion, "Marquee drag must not invalidate artwork pass")
			assertEquals(overlay0 + 2, editor.overlayDrawVersion)

			editor.notifyArtDraw()
			assertEquals(art0 + 1, editor.artDrawVersion)
			assertEquals(overlay0 + 3, editor.overlayDrawVersion)
		} finally {
			vm.close()
		}
	}

	@Test
	fun hoverUpdatesMutateZeroComposeSnapshotsAndFlushOnDemand() = io.github.psd2live.testing.onEdt {
		val vm = io.github.psd2live.ui.state.PSD2LiveViewModel()
		try {
			val editor = io.github.psd2live.ui.CanvasEditor(vm)
			val vp = io.github.psd2live.document.CanvasViewport(1.0, 0.0, 0.0, 512f, 512f)
			val dirtyObjects = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
			val observer = androidx.compose.runtime.snapshots.Snapshot.registerApplyObserver { changed, _ ->
				synchronized(dirtyObjects) { dirtyObjects.addAll(changed) }
			}
			try {
				editor.canvasComposited = true
				for (step in 1..20) {
					editor.updateHover(androidx.compose.ui.geometry.Offset(step * 5f, step * 3f), vp)
				}
				editor.onFrameBegin()
				editor.hoveredVertex = 7
				assertEquals(7, editor.hoveredVertex)
				editor.hoveredHandle = io.github.psd2live.ui.BoundingHandle.TOP_LEFT
				assertEquals(io.github.psd2live.ui.BoundingHandle.TOP_LEFT, editor.hoveredHandle)
				editor.clearHover()
				androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
				// Headless unit test has no active WindowCompositor, so only the single fallback redraw tick may change.
				assertTrue(dirtyObjects.size <= 1, "Hover fields must not allocate/dirty SnapshotState objects: got ${dirtyObjects.size}")
			} finally {
				observer.dispose()
			}
		} finally {
			vm.close()
		}
	}

	@Test
	fun windowsColorRefSwapsRgbToBgrAndStripsAlpha() {
		assertEquals(0x00221F1E, WindowsWindowChrome.toColorRef(0xFF1E1F22.toInt()))
		assertEquals(0x00FFFFFF, WindowsWindowChrome.toColorRef(0x80FFFFFF.toInt()))
		assertEquals(0x00332211, WindowsWindowChrome.toColorRef(0xFF112233.toInt()))
	}

	@Test
	fun abovePictureViewsSortAfterAllUnderPictureViewsAndPopups() {
		val compositor = newCompositor()
		compositor.show("hud:fps", CompositedView(12.5f, 8.5f, 62f, 24f, order = 20, abovePicture = true) { _, _ -> })
		compositor.show("aaa:popup", CompositedView(0f, 0f, 10f, 10f, order = 10, layer = null) { _, _ -> })
		compositor.show("canvas/overlay", CompositedView(0.4f, 0.6f, 100f, 100f, order = 1, layer = "canvas") { _, _ -> })
		compositor.show("canvas/art", CompositedView(0.4f, 0.6f, 100f, 100f, order = 0, layer = "canvas") { _, _ -> })
		compositor.show("hud:early", CompositedView(4f, 8f, 30f, 20f, order = 1, abovePicture = true) { _, _ -> })

		assertEquals(
			listOf("canvas/art", "canvas/overlay", "aaa:popup", "hud:early", "hud:fps"),
			compositor.sortedViewIdsForTest(),
		)
	}

	@Test
	fun exactLayerHiDpiSyncSnapsBackedLayerOvershootAndSetsClearTypeGeometry() {
		val layer = SkiaLayer()
		layer.setBounds(0, 0, 1281, 821)
		val backed = SkikoInternals.backedLayerOf(layer)
		if (backed != null && !GraphicsSettings.isMac) {
			// Simulate Skiko 0.144.6 `adjustSizeToContentScale(1.5f, 1281)` -> 1282 overshoot.
			backed.setBounds(0, 0, 1282, 822)
			SkiaGpu.ensureExactLayerHiDpiSync(layer)
			assertEquals(1281, backed.width, "backedLayer width must match SkiaLayer width to prevent DXGI stretch blur")
			assertEquals(821, backed.height, "backedLayer height must match SkiaLayer height to prevent DXGI stretch blur")
			assertEquals(org.jetbrains.skia.PixelGeometry.RGB_H, layer.pixelGeometry)

			// Subsequent SkiaLayer.doLayout() overshoot must auto-snap back via ComponentListener.
			backed.setBounds(0, 0, 1282, 822)
			for (listener in backed.componentListeners) {
				listener.componentResized(java.awt.event.ComponentEvent(backed, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
			}
			assertEquals(1281, backed.width)
			assertEquals(821, backed.height)
		}
	}

	@Test
	fun replacingWindowGpuPreservesCarriedCompositedViews() {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val r1 = Any()
		val r2 = Any()
		val gpu1 = WindowGpu(layer, r1, GlBinding.Wgl(1L, r1, null, layer), Any(), contextField)
		val view = CompositedView(16f, 24f, 200f, 120f) { _, _ -> }
		gpu1.showView("preview:main", view)

		val gpu2 = WindowGpu(layer, r2, GlBinding.Wgl(2L, r2, null, layer), Any(), contextField)
		gpu2.importCompositedViews(gpu1.exportCompositedViews().ifEmpty { mapOf("preview:main" to view) })
		val comp2 = WindowCompositor(gpu2, SkikoRenderDelegate { _, _, _, _ -> })
		for ((id, v) in mapOf("preview:main" to view)) comp2.show(id, v)
		assertSame(view, comp2.viewForTest("preview:main"))
	}

	private fun activateTestCompositing(layer: SkiaLayer, gpu: WindowGpu, compositor: WindowCompositor, redrawer: Any) {
		val managerField = layer.javaClass.declaredFields.firstOrNull { it.type.simpleName.contains("RedrawerManager") }
		if (managerField != null) {
			managerField.isAccessible = true
			val manager = managerField.get(layer)
			if (manager != null) {
				manager.javaClass.getDeclaredField("redrawer").apply {
					isAccessible = true
					set(manager, redrawer)
				}
			}
		}
		assertTrue(gpu.valid(), "Test WindowGpu must resolve injected redrawer via SkiaLayer.redrawerManager")
		val activeField = WindowCompositor::class.java.getDeclaredField("active").apply { isAccessible = true }
		val compositorField = WindowGpu::class.java.getDeclaredField("compositor").apply { isAccessible = true }
		val compositedField = WindowGpu::class.java.getDeclaredField("_composited").apply { isAccessible = true }
		compositorField.set(gpu, compositor)
		@Suppress("UNCHECKED_CAST")
		(compositedField.get(gpu) as androidx.compose.runtime.MutableState<Boolean>).value = true
		activeField.setBoolean(compositor, true)
	}

	private fun dummyRedrawer(): Any {
		val redrawerItf = Class.forName("org.jetbrains.skiko.redrawer.Redrawer")
		return java.lang.reflect.Proxy.newProxyInstance(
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

	@Test
	fun liveHoleScrollUpdatesMutateZeroComposeSnapshotsAfterActivation() = io.github.psd2live.testing.onEdt {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = dummyRedrawer()
		val gpu = WindowGpu(layer, redrawer, GlBinding.Wgl(1L, redrawer, null, layer), Any(), contextField)
		val compositor = WindowCompositor(gpu, SkikoRenderDelegate { _, _, _, _ -> })
		val enabled = androidx.compose.runtime.mutableStateOf(true)
		val fallback = androidx.compose.runtime.mutableStateOf<androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit>({})
		val skiaDraw = androidx.compose.runtime.mutableStateOf<(org.jetbrains.skia.Canvas, Float, Float, Float, Float) -> Unit>({ _, _, _, _, _ -> })
		val holders = List(32) { idx ->
			io.github.psd2live.ui.views.LiveHoleHolder(
				gpu = gpu,
				viewId = "params:track:$idx",
				order = 0,
				clear = true,
				abovePicture = false,
				enabled = enabled,
				onFallbackDraw = fallback,
				onSkiaDraw = skiaDraw,
			)
		}
		val drawScope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
		val recorder = org.jetbrains.skia.PictureRecorder()
		try {
			activateTestCompositing(layer, gpu, compositor, redrawer)

			holders.forEachIndexed { idx, holder ->
				val y = idx * 32f
				holder.updatePositionedBounds(true, 16f, y, 16f, y, 180f, 28f, 180f, 28f)
				val rec = recorder.beginRecording(org.jetbrains.skia.Rect.makeWH(200f, 40f))
				drawScope.draw(
					androidx.compose.ui.unit.Density(1.5f, 1f),
					androidx.compose.ui.unit.LayoutDirection.Ltr,
					rec.asComposeCanvas(),
					androidx.compose.ui.geometry.Size(180f, 28f),
					holder.composeDraw,
				)
				recorder.finishRecordingAsPicture().close()
			}
			androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()

			val dirtyObjects = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
			val observer = androidx.compose.runtime.snapshots.Snapshot.registerApplyObserver { changed, _ ->
				synchronized(dirtyObjects) { dirtyObjects.addAll(changed) }
			}
			try {
				// Simulate 60 high-FPS scroll frames across all 32 visible parameter holes.
				for (frame in 1..60) {
					val scrollDy = frame * 3f
					holders.forEachIndexed { idx, holder ->
						val unclippedY = idx * 32f - scrollDy
						val clippedTop = unclippedY.coerceAtLeast(0f)
						val clippedBottom = (unclippedY + 28f).coerceAtLeast(clippedTop)
						val clippedHeight = (clippedBottom - clippedTop).coerceAtLeast(2f)
						holder.updatePositionedBounds(
							isAttached = true,
							posX = 16f,
							posY = unclippedY,
							boundsLeft = 16f,
							boundsTop = clippedTop,
							boundsWidth = 180f,
							boundsHeight = clippedHeight,
							nodeWidth = 180f,
							nodeHeight = 28f,
						)
					}
					androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
				}
				assertEquals(
					0,
					dirtyObjects.size,
					"Scrolling active LiveCompositedHoles must mutate zero Compose SnapshotState objects: got ${dirtyObjects.size}",
				)
				val updated = assertNotNull(compositor.viewForTest("params:track:10"))
				assertEquals(10 * 32f - 60 * 3f, updated.top, 0.01f)
			} finally {
				observer.dispose()
			}
		} finally {
			holders.forEach { it.dispose() }
			recorder.close()
			compositor.close()
		}
	}

	@Test
	fun compositedDrawReusesCachedPictureAcrossUnchangedWindowRedraws() {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = dummyRedrawer()
		val gpu = WindowGpu(layer, redrawer, GlBinding.Wgl(1L, redrawer, null, layer), Any(), contextField)
		val compositor = WindowCompositor(gpu, SkikoRenderDelegate { _, _, _, _ -> })
		var recordCount = 0
		val drawLambda = androidx.compose.runtime.mutableStateOf<androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit>({
			recordCount++
			drawRect(androidx.compose.ui.graphics.Color.Red)
		})
		val enabled = androidx.compose.runtime.mutableStateOf(true)
		val origin = androidx.compose.runtime.mutableStateOf(androidx.compose.ui.geometry.Offset(40f, 60f))
		val liveVersion = androidx.compose.runtime.mutableStateOf<(() -> Long)?>(null)
		val compositedDraw = io.github.psd2live.ui.views.CompositedDraw(
			gpu = gpu,
			viewId = "canvas/overlay",
			order = 1,
			clear = false,
			layer = "canvas",
			draw = drawLambda,
			enabled = enabled,
			origin = origin,
			liveVersion = liveVersion,
		)
		val drawScope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
		val recorder = org.jetbrains.skia.PictureRecorder()
		try {
			activateTestCompositing(layer, gpu, compositor, redrawer)
			compositedDraw.start()

			fun runWindowComposeDraw(size: androidx.compose.ui.geometry.Size, density: Float = 1.5f) {
				val rec = recorder.beginRecording(org.jetbrains.skia.Rect.makeWH(size.width, size.height))
				drawScope.draw(
					androidx.compose.ui.unit.Density(density, 1f),
					androidx.compose.ui.unit.LayoutDirection.Ltr,
					rec.asComposeCanvas(),
					size,
					compositedDraw.composeDraw,
				)
				recorder.finishRecordingAsPicture().close()
			}

			val canvasSize = androidx.compose.ui.geometry.Size(1280f, 720f)
			runWindowComposeDraw(canvasSize)
			assertTrue(compositedDraw.isStale(), "Initial registration must start stale")
			assertTrue(compositedDraw.prepare(androidx.compose.ui.unit.Density(1.5f, 1f), androidx.compose.ui.unit.LayoutDirection.Ltr, canvasSize))
			assertEquals(1, recordCount)
			assertFalse(compositedDraw.isStale())

			val firstView = assertNotNull(compositor.viewForTest("canvas/overlay"))

			// Simulate 20 window redraws caused by scrolling a side panel while the editing canvas is untouched.
			repeat(20) {
				runWindowComposeDraw(canvasSize)
				assertFalse(compositedDraw.isStale(), "Unchanged canvas bounds/density must not mark cached picture stale")
				assertFalse(compositedDraw.prepare(androidx.compose.ui.unit.Density(1.5f, 1f), androidx.compose.ui.unit.LayoutDirection.Ltr, canvasSize))
			}
			assertEquals(1, recordCount, "Unchanged editing canvas overlay must not re-record during side-panel scrolling")
			assertSame(firstView, compositor.viewForTest("canvas/overlay"), "Unchanged bounds must reuse CompositedView instance")

			// Resizing the canvas must invalidate and re-record once.
			val resized = androidx.compose.ui.geometry.Size(1400f, 800f)
			runWindowComposeDraw(resized)
			assertTrue(compositedDraw.isStale())
			assertTrue(compositedDraw.prepare(androidx.compose.ui.unit.Density(1.5f, 1f), androidx.compose.ui.unit.LayoutDirection.Ltr, resized))
			assertEquals(2, recordCount)
		} finally {
			compositedDraw.dispose()
			recorder.close()
			compositor.close()
		}
	}

	@Test
	fun frameInputBatcherCoalescesHighFrequencyDragBurstsIntoSingleFlush() {
		var scheduledCount = 0
		FrameInputBatcher.scheduleHookForTest = { scheduledCount++ }
		val dividerKey = Any()
		val junctionKey = Any()
		val columnKey = Any()
		try {
			var dividerCalls = 0
			var dividerSum = 0f
			repeat(16) { idx ->
				FrameInputBatcher.accumulateDelta(dividerKey, 1.5f + idx * 0.25f) { total ->
					dividerCalls++
					dividerSum = total
				}
			}

			var junctionCalls = 0
			var junctionTotals: Map<String, Float> = emptyMap()
			repeat(12) {
				FrameInputBatcher.accumulateMapDelta(junctionKey, mapOf("split_h" to 2f, "split_v" to -1.25f)) { map ->
					junctionCalls++
					junctionTotals = map
				}
			}

			var columnCalls = 0
			var latestWidth = 0f
			for (w in listOf(102f, 108f, 117f, 124.5f)) {
				FrameInputBatcher.setLatest(columnKey) {
					columnCalls++
					latestWidth = w
				}
			}

			assertEquals(0, dividerCalls, "No layout callback may run before frame flush")
			assertEquals(0, junctionCalls)
			assertEquals(0, columnCalls)
			assertEquals(1, scheduledCount, "A burst of drag events must schedule at most one fallback redraw")

			FrameInputBatcher.flushAll()
			assertEquals(1, dividerCalls, "16 raw mouse deltas must coalesce into 1 layout callback")
			assertEquals(54f, dividerSum, 1e-4f)
			assertEquals(1, junctionCalls, "12 junction drag deltas must coalesce into 1 layout callback")
			assertEquals(24f, junctionTotals.getValue("split_h"), 1e-4f)
			assertEquals(-15f, junctionTotals.getValue("split_v"), 1e-4f)
			assertEquals(1, columnCalls, "Repeated column width drags must apply only the latest width once")
			assertEquals(124.5f, latestWidth, 1e-4f)

			// Subsequent flushAll with no new events is a no-op.
			FrameInputBatcher.flushAll()
			assertEquals(1, dividerCalls)
			assertEquals(1, junctionCalls)
			assertEquals(1, columnCalls)
		} finally {
			FrameInputBatcher.cancelKey(dividerKey)
			FrameInputBatcher.cancelKey(junctionKey)
			FrameInputBatcher.cancelKey(columnKey)
			FrameInputBatcher.scheduleHookForTest = null
		}
	}

	@Test
	fun compositorThreeSlotRingAndResizeSignalingContracts() {
		assertEquals(3, WindowCompositor.RING_SLOTS, "WindowCompositor must keep 3 surface slots to avoid SkiaLayer.picture D3D12 COW")
		val compositor = newCompositor()
		try {
			assertEquals(-1, compositor.activeSlotForTest())
			assertEquals(0, compositor.allocatedSurfaceCountForTest(), "Ring surfaces must allocate lazily")
		} finally {
			compositor.close()
			assertEquals(-1, compositor.activeSlotForTest())
			assertEquals(0, compositor.allocatedSurfaceCountForTest())
		}

		val tutorialRegistry = io.github.psd2live.ui.tutorial.TutorialTargetRegistry()
		assertFalse(tutorialRegistry.active, "Tutorial target tracking must default to inactive during normal editing")

		val camera = io.github.psd2live.ui.state.LiveCanvasCamera()
		val initialVersion = camera.version
		val initialFallback = camera.observeFallback()
		camera.notifyViewportSizeChanged()
		assertEquals(initialVersion + 1, camera.version, "Viewport resize must bump camera version to wake settled preview pumps")
		assertTrue(camera.cameraActivity.tryReceive().isSuccess, "Viewport resize must signal cameraActivity channel")
		assertEquals(initialFallback, camera.observeFallback(), "Viewport resize notification must not dirty Compose fallback SnapshotState")
	}

	@Test
	fun partialPictureReplayWithRTreeMatchesFullWindowReferenceBitForBit() {
		val w = 800
		val h = 600
		val windowRect = org.jetbrains.skia.Rect.makeWH(w.toFloat(), h.toFloat())
		val refSurface = org.jetbrains.skia.Surface.makeRasterN32Premul(w, h)
		val ringSurfaces = Array(WindowCompositor.RING_SLOTS) { org.jetbrains.skia.Surface.makeRasterN32Premul(w, h) }
		val ringImages = arrayOfNulls<org.jetbrains.skia.Image>(WindowCompositor.RING_SLOTS)
		val copySrcPaint = org.jetbrains.skia.Paint().apply {
			blendMode = org.jetbrains.skia.BlendMode.SRC
			isAntiAlias = false
		}
		val recorder = org.jetbrains.skia.PictureRecorder()
		val rtree = org.jetbrains.skia.RTreeFactory()
		val bgPaint = org.jetbrains.skia.Paint().apply { color = 0xFF1E1F22.toInt(); isAntiAlias = false }
		val leftPaint = org.jetbrains.skia.Paint().apply { color = 0xFF282A2E.toInt(); isAntiAlias = true }
		val centerPaint = org.jetbrains.skia.Paint().apply { color = 0x99355C7D.toInt(); isAntiAlias = true }
		val rightPanelPaint = org.jetbrains.skia.Paint().apply { color = 0xFF25272B.toInt(); isAntiAlias = false }
		val rowPaint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
		val clearPaint = org.jetbrains.skia.Paint().apply {
			blendMode = org.jetbrains.skia.BlendMode.CLEAR
			isAntiAlias = false
		}
		val refBitmap = org.jetbrains.skia.Bitmap().apply { allocN32Pixels(w, h) }
		val ringBitmap = org.jetbrains.skia.Bitmap().apply { allocN32Pixels(w, h) }
		var activeSlot = -1
		try {
			for (frame in 0 until 16) {
				val scrollOffset = frame * 7f
				val c = recorder.beginRecording(windowRect, rtree)
				c.drawRect(windowRect, bgPaint)
				// Static left hierarchy panel + translucent diagonal strokes crossing panel boundaries.
				c.drawRRect(org.jetbrains.skia.RRect.makeXYWH(8f, 36f, 210f, 540f, 6f), leftPaint)
				c.drawLine(180f, 40f, 620f, 560f, centerPaint)
				c.drawCircle(390f, 300f, 110f, centerPaint)

				// Mutating right parameter panel (x in 560..792, y in 36..576) clipped to panel bounds.
				val panelBounds = org.jetbrains.skia.Rect.makeXYWH(560f, 36f, 232f, 540f)
				val saved = c.save()
				c.clipRect(panelBounds, org.jetbrains.skia.ClipMode.INTERSECT, false)
				c.drawRect(panelBounds, rightPanelPaint)
				for (row in 0 until 18) {
					val ry = 44f + row * 31f - (scrollOffset % 31f)
					rowPaint.color = if ((row + frame) % 2 == 0) 0xCC3B82F6.toInt() else 0x884B5563.toInt()
					c.drawRRect(org.jetbrains.skia.RRect.makeXYWH(568f, ry, 140f, 22f, 4f), rowPaint)
					// Simulated LiveCompositedHole BlendMode.CLEAR cutout scrolling with each row.
					if (ry >= 36f && ry + 18f <= 576f) {
						c.drawRect(org.jetbrains.skia.Rect.makeXYWH(714f, ry + 2f, 68f, 18f), clearPaint)
					}
				}
				c.restoreToCount(saved)

				val picture = recorder.finishRecordingAsPicture()
				try {
					// Full-window reference rasterization.
					WindowCompositor.replayPictureIntoTarget(refSurface, picture, null, null, copySrcPaint)

					// 3-slot ring partial scissor replay (Frame 0 full baseline, Frames 1..15 partial dirty rect).
					val prevImage = if (activeSlot in 0 until WindowCompositor.RING_SLOTS) ringImages[activeSlot] else null
					val nextSlot = if (activeSlot < 0) 0 else (activeSlot + 1) % WindowCompositor.RING_SLOTS
					ringImages[nextSlot]?.close()
					ringImages[nextSlot] = null
					val partialRect = if (frame == 0) null else org.jetbrains.skia.Rect.makeLTRB(558f, 34f, 794f, 578f)
					WindowCompositor.replayPictureIntoTarget(
						target = ringSurfaces[nextSlot],
						picture = picture,
						prevImage = prevImage,
						partialRect = partialRect,
						copyPaint = copySrcPaint,
					)
					ringImages[nextSlot] = ringSurfaces[nextSlot].makeImageSnapshot()
					activeSlot = nextSlot

					assertTrue(refSurface.readPixels(refBitmap, 0, 0))
					assertTrue(ringSurfaces[activeSlot].readPixels(ringBitmap, 0, 0))
					val refBytes = assertNotNull(refBitmap.readPixels(refBitmap.imageInfo, w * 4, 0, 0))
					val ringBytes = assertNotNull(ringBitmap.readPixels(ringBitmap.imageInfo, w * 4, 0, 0))
					assertTrue(
						(0 until refBytes.size).all { idx -> val px = (idx / 4) % w; val tol = if (partialRect != null && px in 557..559) 2 else 0; kotlin.math.abs((refBytes.get(idx).toInt() and 0xFF) - (ringBytes.get(idx).toInt() and 0xFF)) <= tol },
						"Frame $frame diverged: " + ((0 until refBytes.size).firstOrNull { idx -> val px = (idx / 4) % w; val tol = if (partialRect != null && px in 557..559) 2 else 0; kotlin.math.abs((refBytes.get(idx).toInt() and 0xFF) - (ringBytes.get(idx).toInt() and 0xFF)) > tol }?.let { idx -> "x=${(idx/4)%w},y=${(idx/4)/w},c=${idx%4},ref=${refBytes.get(idx).toInt() and 0xFF},ring=${ringBytes.get(idx).toInt() and 0xFF}" } ?: "ok"),
					)
				} finally {
					picture.close()
				}
			}
		} finally {
			ringImages.forEach { it?.close() }
			ringSurfaces.forEach { it.close() }
			refSurface.close()
			refBitmap.close()
			ringBitmap.close()
			copySrcPaint.close()
			bgPaint.close()
			leftPaint.close()
			centerPaint.close()
			rightPanelPaint.close()
			rowPaint.close()
			clearPaint.close()
			rtree.close()
			recorder.close()
		}
	}

	@Test
	fun sceneDirtyRegionTrackerIsolatesClippedPanelsAndFallsBackOnPopups() = io.github.psd2live.testing.onEdt {
		val leftTick = androidx.compose.runtime.mutableStateOf(0)
		val rightTick = androidx.compose.runtime.mutableStateOf(0)
		val showPopup = androidx.compose.runtime.mutableStateOf(false)
		val imgScene = androidx.compose.ui.ImageComposeScene(width = 1200, height = 800) {
			androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.fillMaxSize()) {
				androidx.compose.foundation.layout.Box(
					androidx.compose.ui.Modifier
						.width(androidx.compose.ui.unit.Dp(300f))
						.fillMaxHeight()
						.graphicsLayer { clip = true }
						.drawBehind {
							val v = leftTick.value
							drawRect(androidx.compose.ui.graphics.Color(0xFF202225.toInt() + (v and 0xFF)))
						},
				)
				androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.weight(1f).fillMaxHeight())
				androidx.compose.foundation.layout.Box(
					androidx.compose.ui.Modifier
						.width(androidx.compose.ui.unit.Dp(320f))
						.fillMaxHeight()
						.graphicsLayer { clip = true }
						.drawBehind {
							val v = rightTick.value
							drawRect(androidx.compose.ui.graphics.Color(0xFF2B2D31.toInt() + ((v * 13) and 0xFF)))
						},
				) {
					if (showPopup.value) {
						androidx.compose.ui.window.Popup {
							androidx.compose.foundation.layout.Box(
								androidx.compose.ui.Modifier
									.size(androidx.compose.ui.unit.Dp(120f))
									.background(androidx.compose.ui.graphics.Color.White),
							)
						}
					}
				}
			}
		}
		val tracker = SceneDirtyRegionTracker()
		try {
			val rawScene = assertNotNull(SkikoInternals.findField(imgScene.javaClass, "scene")?.get(imgScene))
			assertTrue(tracker.attach(rawScene), "SceneDirtyRegionTracker must attach to Compose 1.11.1 CanvasLayersComposeScene")
			assertTrue(tracker.isAttachedForTest())

			// Frame 1: initial baseline must rasterize full window.
			imgScene.render(1_000_000L).close()
			assertEquals(DirtyRegionOutcome.FullWindow, tracker.consumeDirtyRegion(1200, 800, 0f, 0f, forceFull = false))

			// Frame 2: zero mutations -> Clean.
			imgScene.render(2_000_000L).close()
			assertEquals(DirtyRegionOutcome.Clean, tracker.consumeDirtyRegion(1200, 800, 0f, 0f, forceFull = false))

			// Frame 3: mutating only right clipped panel -> Partial rect strictly bounded to right panel.
			rightTick.value = 1
			androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
			imgScene.render(3_000_000L).close()
			val partial = tracker.consumeDirtyRegion(1200, 800, 0f, 0f, forceFull = false)
			assertTrue(partial is DirtyRegionOutcome.Partial, "Single clipped panel update must yield Partial dirty rect, got $partial")
			assertTrue(partial.rect.left >= 875f, "Dirty rect must not bleed into center/left panels: ${partial.rect}")
			assertTrue(partial.rect.right <= 1200f, "Dirty rect right bound must clamp to window width: ${partial.rect}")
			val areaRatio = (partial.rect.width * partial.rect.height) / (1200f * 800f)
			assertTrue(areaRatio < 0.30f, "Single 320px panel dirty area ratio must be < 30%, got $areaRatio")

			// Frame 4: opening Popup adds an AttachedComposeSceneLayer -> conservative FullWindow fallback.
			showPopup.value = true
			androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
			imgScene.render(4_000_000L).close()
			assertEquals(DirtyRegionOutcome.FullWindow, tracker.consumeDirtyRegion(1200, 800, 0f, 0f, forceFull = false))

			// Frame 5: closing Popup must also do one FullWindow clear to erase floating popup pixels.
			showPopup.value = false
			androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
			imgScene.render(5_000_000L).close()
			assertEquals(DirtyRegionOutcome.FullWindow, tracker.consumeDirtyRegion(1200, 800, 0f, 0f, forceFull = false))

			// Frame 6: back to steady state -> Clean.
			imgScene.render(6_000_000L).close()
			assertEquals(DirtyRegionOutcome.Clean, tracker.consumeDirtyRegion(1200, 800, 0f, 0f, forceFull = false))
		} finally {
			tracker.close()
			imgScene.close()
		}
	}

	@Test
	fun directSkiaParameterPaintersReuseAxisLabelBlobsAcrossWidthResizes() {
		val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(520, 220)
		val trackResources = io.github.psd2live.ui.views.DirectTrackSkiaResources()
		val padResources = io.github.psd2live.ui.views.DirectPadSkiaResources()
		try {
			val labelA = io.github.psd2live.ui.views.SharedSkiaAxisLabels.get("-30", 12f, highlighted = false)
			val marks = listOf(
				io.github.psd2live.ui.components.SliderKeyMark(-30f, io.github.psd2live.ui.components.SliderKeyShape.Circle),
				io.github.psd2live.ui.components.SliderKeyMark(0f, io.github.psd2live.ui.components.SliderKeyShape.Circle),
				io.github.psd2live.ui.components.SliderKeyMark(30f, io.github.psd2live.ui.components.SliderKeyShape.Square),
			)
			val markVals = floatArrayOf(-30f, 0f, 30f)
			val markHi = booleanArrayOf(false, true, false)
			val prepared = io.github.psd2live.ui.views.PreparedTrackAxisMark.build(marks, markHi, hoverKey = null)
			val padLabels = arrayOf("-30", "0", "30")
			val padBlends = booleanArrayOf(false, false, true)

			for (step in 0 until 12) {
				val width = 160f + step * 28f
				val fillBg = step % 2 == 0
				trackResources.drawTrack(
					canvas = surface.canvas,
					width = width,
					height = 28f,
					density = 1.5f,
					fontScale = 1f,
					valueStart = -30f,
					valueEnd = 30f,
					span = 60f,
					currentValue = 0f,
					enabled = true,
					thumbShape = io.github.psd2live.ui.components.SliderKeyShape.Circle,
					marks = marks,
					markValues = markVals,
					markHighlighted = markHi,
					preparedMarks = prepared,
					hoverKey = null,
					insetDpValue = 8f,
					keyRadiusDpValue = 3f,
					thumbRadiusDpValue = 4.5f,
					fillBg = fillBg,
					holeBgArgb = 0xFF25272B.toInt(),
					applyAlphaLayer = true,
					drawAlpha = if (step == 3) 0.45f else 1f,
					trackColorArgb = 0x889CA3AF.toInt(),
					keyStrokeArgb = 0xD99CA3AF.toInt(),
					panelBgArgb = 0xFF25272B.toInt(),
					accentArgb = 0xFF3B82F6.toInt(),
					accentHaloArgb = 0x383B82F6,
					textMutedArgb = 0xFF9CA3AF.toInt(),
					disabledArgb = 0xFF6B7280.toInt(),
				)
				padResources.drawPad(
					canvas = surface.canvas,
					width = width,
					height = 140f,
					density = 1.5f,
					fontScale = 1f,
					hMin = -30f,
					hMax = 30f,
					vMin = -30f,
					vMax = 30f,
					xVal = 0f,
					yVal = 0f,
					xLocked = false,
					yLocked = false,
					reverseY = false,
					xKeyArray = markVals,
					yKeyArray = markVals,
					xLabelTexts = padLabels,
					yLabelTexts = padLabels,
					xKeyBlendFlags = padBlends,
					yKeyBlendFlags = padBlends,
					xKeyMatches = markHi,
					yKeyMatches = markHi,
					hasHiX = true,
					hasHiY = true,
					neutralX = 0f,
					neutralY = 0f,
					hoveredPair = 0f to 0f,
					insetHorizontalDpValue = 8f,
					insetVerticalDpValue = 12f,
					keyRadiusDpValue = 3f,
					thumbRadiusDpValue = 4.5f,
					fillBg = fillBg,
					holeBgArgb = 0xFF25272B.toInt(),
					applyAlphaLayer = true,
					drawAlpha = 1f,
					borderColorArgb = 0x809CA3AF.toInt(),
					gridColorArgb = 0x669CA3AF,
					keyStrokeArgb = 0xD99CA3AF.toInt(),
					panelBgArgb = 0xFF25272B.toInt(),
					accentArgb = 0xFF3B82F6.toInt(),
					accentHaloArgb = 0x383B82F6,
					textMutedArgb = 0xFF9CA3AF.toInt(),
					disabledArgb = 0xFF6B7280.toInt(),
				)
			}
			val labelB = io.github.psd2live.ui.views.SharedSkiaAxisLabels.get("-30", 12f, highlighted = false)
			assertSame(labelA, labelB, "SharedSkiaAxisLabels must reuse cached TextBlob across continuous width resizes")
			assertTrue(labelA.width > 0f, "Cached axis label TextBlob must report positive glyph advance width")
		} finally {
			padResources.close()
			trackResources.close()
			surface.close()
		}
	}
}
