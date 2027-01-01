/**
 * Regression tests for P1 rendering fixes, including backend-specific Skia read flushes before
 * native reuse and GpuThumbKey equality/hashCode semantics.
 */
package io.github.psd2live.render

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.testing.onEdt
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RenderP1RegressionTest {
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

	private fun newValidOpenGlWindowGpu(): WindowGpu {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = dummyRedrawer()
		attachDummyRedrawer(layer, redrawer)
		val gpu = WindowGpu(layer, redrawer, GlBinding.Glfw(1L, Thread("test-gl-owner")), Any(), contextField)
		assertTrue(gpu.valid())
		return gpu
	}

	private fun newValidD3d12WindowGpu(): WindowGpu {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = dummyRedrawer()
		attachDummyRedrawer(layer, redrawer)
		val gpu = WindowGpu(layer, redrawer, WindowBackend.Direct3D12Backend(layer, redrawer), Any(), contextField)
		assertTrue(gpu.valid())
		return gpu
	}

	@Test
	fun nativeSkiaReadFlushCoversOpenGlMetalAndD3d12ButSkipsSoftware() {
		assertTrue(needsNativeSkiaReadFlush(P2lRuntime.GPU_BACKEND_OPENGL))
		assertTrue(needsNativeSkiaReadFlush(P2lRuntime.GPU_BACKEND_METAL))
		assertTrue(needsNativeSkiaReadFlush(P2lRuntime.GPU_BACKEND_D3D12))
		assertFalse(needsNativeSkiaReadFlush(P2lRuntime.GPU_BACKEND_SOFTWARE))

		// OpenGL: must resetGLAll() BEFORE flush() and submit(false) to prevent WAR on reused resolve_tex.
		val glEvents = ArrayList<String>()
		assertTrue(
			flushSkiaReadForBackend(
				backend = P2lRuntime.GPU_BACKEND_OPENGL,
				resetGl = { glEvents += "resetGLAll" },
				flush = { glEvents += "flush" },
				submit = { sync -> glEvents += "submit($sync)" },
			),
		)
		assertEquals(listOf("resetGLAll", "flush", "submit(false)"), glEvents)

		// Metal: must flush() and submit(false) without calling resetGLAll().
		val metalEvents = ArrayList<String>()
		assertTrue(
			flushSkiaReadForBackend(
				backend = P2lRuntime.GPU_BACKEND_METAL,
				resetGl = { metalEvents += "resetGLAll" },
				flush = { metalEvents += "flush" },
				submit = { sync -> metalEvents += "submit($sync)" },
			),
		)
		assertEquals(listOf("flush", "submit(false)"), metalEvents)

		// D3D12: must flush() and submit(false) without calling resetGLAll().
		val d3dEvents = ArrayList<String>()
		assertTrue(
			flushSkiaReadForBackend(
				backend = P2lRuntime.GPU_BACKEND_D3D12,
				resetGl = { d3dEvents += "resetGLAll" },
				flush = { d3dEvents += "flush" },
				submit = { sync -> d3dEvents += "submit($sync)" },
			),
		)
		assertEquals(listOf("flush", "submit(false)"), d3dEvents)

		// Software: no Skia GPU flush needed.
		val swEvents = ArrayList<String>()
		assertFalse(
			flushSkiaReadForBackend(
				backend = P2lRuntime.GPU_BACKEND_SOFTWARE,
				resetGl = { swEvents += "resetGLAll" },
				flush = { swEvents += "flush" },
				submit = { sync -> swEvents += "submit($sync)" },
			),
		)
		assertEquals(emptyList(), swEvents)

		// GpuResources pending flag lifecycle.
		val gpu = newValidOpenGlWindowGpu()
		assertFalse(gpu.resources.hasPendingNativeSkiaReadForTest())
		gpu.resources.markNativeSkiaReadPending()
		assertTrue(gpu.resources.hasPendingNativeSkiaReadForTest())
		gpu.resources.flushPendingNativeSkiaReads()
		assertFalse(gpu.resources.hasPendingNativeSkiaReadForTest())
	}

	@Test
	fun gpuThumbKeyEmptyAndNonEmptyContentKeyRespectEqualsHashCodeAndTransitivity() {
		val keyedA = GpuThumbKey(pageIdentity = 123, pageContentKey = "recipe-1", drawableId = "d0", meshFingerprint = 7L, deformerChainSignature = 3)
		val keyedSameContentDiffId = GpuThumbKey(pageIdentity = 456, pageContentKey = "recipe-1", drawableId = "d0", meshFingerprint = 7L, deformerChainSignature = 3)
		val emptyKeySameId = GpuThumbKey(pageIdentity = 123, pageContentKey = "", drawableId = "d0", meshFingerprint = 7L, deformerChainSignature = 3)
		val emptyKeySameId2 = GpuThumbKey(pageIdentity = 123, pageContentKey = "", drawableId = "d0", meshFingerprint = 7L, deformerChainSignature = 3)
		val emptyKeyDiffId = GpuThumbKey(pageIdentity = 456, pageContentKey = "", drawableId = "d0", meshFingerprint = 7L, deformerChainSignature = 3)

		assertEquals(keyedA, keyedSameContentDiffId)
		assertEquals(keyedA.hashCode(), keyedSameContentDiffId.hashCode())
		assertEquals(emptyKeySameId, emptyKeySameId2)
		assertEquals(emptyKeySameId.hashCode(), emptyKeySameId2.hashCode())

		// Empty vs non-empty pageContentKey must never compare equal even when pageIdentity matches.
		assertFalse(keyedA == emptyKeySameId)
		assertFalse(emptyKeySameId == keyedA)
		assertFalse(keyedSameContentDiffId == emptyKeyDiffId)
		assertFalse(emptyKeySameId == emptyKeyDiffId)

		val map = ConcurrentHashMap<GpuThumbKey, String>()
		map[keyedA] = "keyed"
		map[emptyKeySameId] = "identity"
		assertEquals("keyed", map[keyedSameContentDiffId])
		assertEquals("identity", map[emptyKeySameId2])
		assertEquals(2, map.size)
	}

	@Test
	fun gpuThumbnailAtlasDeadContextRetainsSurfacesAndImagesAcrossAllBackends() {
		fun verifyDeadContextRetention(gpu: WindowGpu, label: String) {
			val published = ConcurrentHashMap<GpuThumbKey, GpuThumbSlot>()
			val key = GpuThumbKey(1, "page-$label", "mesh-$label", 42L, 0)
			val surface = Surface.makeRasterN32Premul(32, 32)
			val snap = surface.makeImageSnapshot()
			val retired = surface.makeImageSnapshot()
			val atlas = gpu.resources.service("thumb-test-$label") {
				GpuThumbnailService.GpuThumbnailAtlas(gpu.resources, published).apply {
					addPageForTest(surface, snap, retired, key)
				}
			}
			assertNotNull(published[key])
			assertSame(atlas, gpu.resources.serviceOrNull("thumb-test-$label"))

			val retainedBefore = DeadContextRetainer.sizeForTests()
			gpu.resources.closeWithoutContext()

			assertNull(published[key], "$label: dead-context teardown must clear published slots")
			assertEquals(
				retainedBefore + 3,
				DeadContextRetainer.sizeForTests(),
				"$label: dead-context teardown must retain surface, snapshot, and retired image in DeadContextRetainer",
			)
			assertFalse(surface.isClosed, "$label: dead-context teardown must not close GPU Surface directly")
			assertFalse(snap.isClosed, "$label: dead-context teardown must not close snapshot Image directly")
			assertFalse(retired.isClosed, "$label: dead-context teardown must not close retired Image directly")
		}

		verifyDeadContextRetention(newValidOpenGlWindowGpu(), "OpenGL")
		verifyDeadContextRetention(newValidD3d12WindowGpu(), "D3D12")

		// Live-context close() must close all Skia objects and not retain them.
		val liveGpu = newValidOpenGlWindowGpu()
		val published = ConcurrentHashMap<GpuThumbKey, GpuThumbSlot>()
		val key = GpuThumbKey(2, "page-live", "mesh-live", 99L, 0)
		val surface = Surface.makeRasterN32Premul(32, 32)
		val snap = surface.makeImageSnapshot()
		val retired = surface.makeImageSnapshot()
		val atlas = GpuThumbnailService.GpuThumbnailAtlas(liveGpu.resources, published).apply {
			addPageForTest(surface, snap, retired, key)
		}
		val retainedBefore = DeadContextRetainer.sizeForTests()
		atlas.close()
		assertEquals(retainedBefore, DeadContextRetainer.sizeForTests(), "Normal close() must not leak into DeadContextRetainer")
		assertTrue(surface.isClosed)
		assertTrue(snap.isClosed)
		assertTrue(retired.isClosed)
		assertNull(published[key])
	}

	@Test
	fun gpuThumbnailServiceGatesOnSoftwareCanvasSafeOpenGlAndCanvasGpuFailed() = onEdt {
		val prevOptions = GraphicsSettings.current
		val failedField = CanvasGpu::class.java.getDeclaredField("_failed").apply { isAccessible = true }
		@Suppress("UNCHECKED_CAST")
		val failedState = failedField.get(CanvasGpu) as androidx.compose.runtime.MutableState<Boolean>
		val prevFailed = failedState.value
		val gpu = newValidOpenGlWindowGpu()
		val dummyDrawable = Drawable(
			id = DrawableId("mesh_gate_test"),
			name = "mesh_gate_test",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(
				positions = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
				indices = intArrayOf(0, 1, 2),
			),
			geometryGrid = null,
		)
		val dummyReq = GpuThumbRequest(
			key = GpuThumbKey(1, "page0", "mesh_gate_test", 1L, 0),
			pageImage = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB),
			drawable = dummyDrawable,
			restWorldPositions = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f),
		)
		try {
			GpuThumbnailService.clearForTesting()
			failedState.value = false

			// Normal GPU path: enabled.
			GraphicsSettings.update(prevOptions.copy(renderPath = RenderPath.GPU))
			assertTrue(GpuThumbnailService.isEnabled(gpu))

			// SOFTWARE_CANVAS (including GraphicsStartupRecovery Step 1 SAFE_OPENGL): disabled, zero queued GPU work.
			GraphicsSettings.update(GraphicsStartupRecovery.safeOpenGl(prevOptions))
			assertFalse(GpuThumbnailService.isEnabled(gpu))
			GpuThumbnailService.request(gpu, dummyReq) {}
			assertEquals(0, GpuThumbnailService.pendingCountForTest(gpu), "SAFE_OPENGL must never queue GPU thumbnail work")
			assertNull(GpuThumbnailService.peek(gpu, dummyReq.key))

			// Full SOFTWARE path: disabled.
			GraphicsSettings.update(GraphicsStartupRecovery.safeSoftware(prevOptions))
			assertFalse(GpuThumbnailService.isEnabled(gpu))
			GpuThumbnailService.request(gpu, dummyReq) {}
			assertEquals(0, GpuThumbnailService.pendingCountForTest(gpu))

			// RenderPath.GPU but CanvasGpu.failed == true: disabled.
			GraphicsSettings.update(prevOptions.copy(renderPath = RenderPath.GPU))
			failedState.value = true
			assertFalse(GpuThumbnailService.isEnabled(gpu))
			GpuThumbnailService.request(gpu, dummyReq) {}
			assertEquals(0, GpuThumbnailService.pendingCountForTest(gpu), "CanvasGpu.failed must block GPU thumbnail work")
		} finally {
			failedState.value = prevFailed
			GraphicsSettings.update(prevOptions)
			GpuThumbnailService.clearForTesting()
		}
	}

	@Test
	fun gpuThumbnailServiceNotifiesAllConcurrentCallersWithoutOverwriting() {
		val gpu = onEdt { newValidOpenGlWindowGpu() }
		val prevOptions = GraphicsSettings.current
		val failedField = CanvasGpu::class.java.getDeclaredField("_failed").apply { isAccessible = true }
		@Suppress("UNCHECKED_CAST")
		val failedState = failedField.get(CanvasGpu) as androidx.compose.runtime.MutableState<Boolean>
		val prevFailed = failedState.value
		val dummyDrawable = Drawable(
			id = DrawableId("mesh_multi_listener"),
			name = "mesh_multi_listener",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(
				positions = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
				indices = intArrayOf(0, 1, 2),
			),
			geometryGrid = null,
		)
		val keyA = GpuThumbKey(1, "page0", "mesh_a", 11L, 0)
		val keyB = GpuThumbKey(1, "page0", "mesh_b", 22L, 0)
		val reqA = GpuThumbRequest(keyA, BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB), dummyDrawable, floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f))
		val reqB = GpuThumbRequest(keyB, BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB), dummyDrawable, floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f))
		val dummySurface = Surface.makeRasterN32Premul(8, 8)
		val dummySnap = dummySurface.makeImageSnapshot()
		try {
			GpuThumbnailService.clearForTesting()
			GraphicsSettings.update(prevOptions.copy(renderPath = RenderPath.GPU))
			failedState.value = false
			var notifiedA = 0
			var notifiedB = 0
			GpuThumbnailService.request(gpu, reqA) { notifiedA++ }
			GpuThumbnailService.request(gpu, reqB) { notifiedB++ }
			val stateMethod = GpuThumbnailService::class.java.getDeclaredMethod("stateFor", WindowGpu::class.java).apply { isAccessible = true }
			val st = stateMethod.invoke(GpuThumbnailService, gpu) as GpuThumbnailService.WindowThumbState
			st.slots[keyA] = GpuThumbSlot(dummySnap, 0f, 0f, 8f, 8f)
			st.slots[keyB] = GpuThumbSlot(dummySnap, 0f, 0f, 8f, 8f)
			val atlas = GpuThumbnailService.GpuThumbnailAtlas(gpu.resources, st.slots)
			val resolved = atlas.drainBatch(st, frameId = 1L)
			assertEquals(2, resolved)
			val notifyMethod = GpuThumbnailService::class.java.getDeclaredMethod("notifyBatchListeners", GpuThumbnailService.WindowThumbState::class.java)
				.apply { isAccessible = true }
			notifyMethod.invoke(GpuThumbnailService, st)
			javax.swing.SwingUtilities.invokeAndWait { }
			assertEquals(1, notifiedA, "First requester (e.g. hierarchy tree) must still be notified after second caller registers")
			assertEquals(1, notifiedB, "Second requester (e.g. Compose ArtMeshPreview) must also be notified")
		} finally {
			dummySnap.close()
			dummySurface.close()
			failedState.value = prevFailed
			GraphicsSettings.update(prevOptions)
			GpuThumbnailService.clearForTesting()
			onEdt<Unit> { gpu.dispose() }
		}
	}

	@Test
	fun windowCacheRuntimeToggleOffDetachesDirtyCaptureReleasesSurfacesAndReattachesCleanly() = onEdt {
		val prevOptions = GraphicsSettings.current
		val tick = mutableStateOf(0)
		val imgScene = ImageComposeScene(width = 200, height = 120) {
			Box(
				Modifier
					.fillMaxSize()
					.graphicsLayer { clip = true }
					.drawBehind {
						val v = tick.value
						drawRect(Color(0xFF202225.toInt() + (v and 0xFF)))
					},
			)
		}
		val gpu = newValidOpenGlWindowGpu()
		try {
			GraphicsSettings.update(prevOptions.copy(windowCache = true))
			val rawScene = assertNotNull(SkikoInternals.findField(imgScene.javaClass, "scene")?.get(imgScene))
			val mainOwner = assertNotNull(SkikoInternals.findField(rawScene.javaClass, "mainOwner")?.get(rawScene))
			val ownedLayerManager = assertNotNull(SkikoInternals.findField(mainOwner.javaClass, "ownedLayerManager")?.get(mainOwner))
			val dirtyLayersField = assertNotNull(SkikoInternals.findField(ownedLayerManager.javaClass, "dirtyLayers"))
			val originalDirtyList = dirtyLayersField.get(ownedLayerManager)

			val delegate = SkikoRenderDelegate { _, _, _, _ -> }
			gpu.installExternalCompositor(delegate, hasInvalidations = { true }, sceneObject = rawScene)
			val initialCompositor = assertNotNull(gpu.compositor)
			val testView = CompositedView(10f, 10f, 80f, 60f) { _, _ -> }
			gpu.showView("preview:toggle", testView)

			// Attach SceneDirtyRegionTracker (via WindowCompositor.dirtyTracker) and populate 3-slot surface ring.
			val dirtyTrackerField = WindowCompositor::class.java.getDeclaredField("dirtyTracker").apply { isAccessible = true }
			val tracker = dirtyTrackerField.get(initialCompositor) as SceneDirtyRegionTracker
			assertTrue(tracker.attach(rawScene), "SceneDirtyRegionTracker must attach when windowCache=true")
			val installedWrapper = dirtyLayersField.get(ownedLayerManager)
			assertTrue(installedWrapper !== originalDirtyList, "DirtyLayerCaptureList must wrap dirtyLayers while attached")

			val surfacesField = WindowCompositor::class.java.getDeclaredField("surfaces").apply { isAccessible = true }
			val imagesField = WindowCompositor::class.java.getDeclaredField("images").apply { isAccessible = true }
			@Suppress("UNCHECKED_CAST")
			val ringSurfaces = surfacesField.get(initialCompositor) as Array<Surface?>
			@Suppress("UNCHECKED_CAST")
			val ringImages = imagesField.get(initialCompositor) as Array<Image?>
			val createdSurfaces = Array(WindowCompositor.RING_SLOTS) { Surface.makeRasterN32Premul(32, 32) }
			val createdImages = Array(WindowCompositor.RING_SLOTS) { idx -> createdSurfaces[idx].makeImageSnapshot() }
			for (i in 0 until WindowCompositor.RING_SLOTS) {
				ringSurfaces[i] = createdSurfaces[i]
				ringImages[i] = createdImages[i]
			}
			assertEquals(3, initialCompositor.allocatedSurfaceCountForTest())

			// Dirty a Compose layer while attached.
			imgScene.render(1_000_000L).close()
			tick.value = 1
			Snapshot.sendApplyNotifications()
			imgScene.render(2_000_000L).close()

			// Toggle windowCache -> false at runtime.
			GraphicsSettings.update(prevOptions.copy(windowCache = false))
			val afterOff = gpu.syncCompositorForRuntimeToggle(releaseGpuResources = true) {
				WindowCompositor(gpu, delegate, directHasInvalidations = { true }, directSceneObject = rawScene)
			}
			assertNull(afterOff)
			assertNull(gpu.compositor, "windowCache=false must close and clear WindowCompositor")
			assertEquals(0, initialCompositor.allocatedSurfaceCountForTest(), "3-slot ring surfaces must be cleared")
			for (i in 0 until WindowCompositor.RING_SLOTS) {
				assertTrue(createdSurfaces[i].isClosed, "Surface slot $i must be closed on windowCache=false")
				assertTrue(createdImages[i].isClosed, "Image slot $i must be closed on windowCache=false")
			}
			assertSame(
				originalDirtyList,
				dirtyLayersField.get(ownedLayerManager),
				"OwnedLayerManagerImpl.dirtyLayers must restore original list on windowCache=false",
			)
			assertFalse(tracker.isAttachedForTest())
			assertEquals(0, tracker.capturedDirtyCountForTest(), "capturedDirty must be cleared on detach")

			// Continued Compose mutations while windowCache=false must NOT leak into capturedDirty.
			tick.value = 2
			Snapshot.sendApplyNotifications()
			imgScene.render(3_000_000L).close()
			assertEquals(0, tracker.capturedDirtyCountForTest(), "Compose renders with windowCache=false must leak 0 OwnedLayers")

			// Even a stale reference to the detached DirtyLayerCaptureList must not capture into capturedDirty.
			@Suppress("UNCHECKED_CAST")
			val staleWrapper = installedWrapper as MutableList<Any?>
			val sentinel = Any()
			staleWrapper.add(sentinel)
			staleWrapper.remove(sentinel)
			assertEquals(0, tracker.capturedDirtyCountForTest(), "Detached DirtyLayerCaptureList must be an inert pass-through")

			// Toggle windowCache -> true at runtime: must recreate WindowCompositor, preserve carried views, and re-attach cleanly.
			GraphicsSettings.update(prevOptions.copy(windowCache = true))
			val recreated = gpu.syncCompositorForRuntimeToggle(releaseGpuResources = true) {
				WindowCompositor(gpu, delegate, directHasInvalidations = { true }, directSceneObject = rawScene)
			}
			assertNotNull(recreated, "windowCache=true must recreate WindowCompositor")
			assertSame(recreated, gpu.compositor)
			assertSame(testView, recreated.viewForTest("preview:toggle"), "Carried CompositedViews must survive toggle round-trip")
			val recreatedTracker = dirtyTrackerField.get(recreated) as SceneDirtyRegionTracker
			assertTrue(recreatedTracker.attach(rawScene), "SceneDirtyRegionTracker must re-attach cleanly on toggle back to true")
			assertTrue(dirtyLayersField.get(ownedLayerManager) !== originalDirtyList)

			// Final cleanup restores original list cleanly.
			recreated.close(releaseGpuResources = true)
			assertSame(originalDirtyList, dirtyLayersField.get(ownedLayerManager))
		} finally {
			gpu.dispose()
			GraphicsSettings.update(prevOptions)
			imgScene.close()
		}
	}
}
