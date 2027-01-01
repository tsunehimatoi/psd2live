/** Contract tests verifying desktop Skiko and Compose internal reflection hooks and dead-context teardown safety. */
package io.github.psd2live.render

import io.github.psd2live.ui.RenderPreviewBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.SurfaceProps
import org.jetbrains.skiko.SkiaLayer
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SkikoInternalsContractTest {
	@Test fun allDesktopSkikoAndComposeInternalContractsExistOnClasspath() {
		val missing = SkikoInternals.verifyDesktopContracts()
		assertTrue(missing.isEmpty(), "Skiko/Compose internal contracts broken: $missing")
	}

	private open class FakeAwtRedrawer(private val disposedFlag: Boolean) {
		@Suppress("unused")
		fun isDisposed(): Boolean = disposedFlag
	}

	@Test fun deadContextTearDownSkipsGpuCloseAndRetainsWrappersSafely() {
		assertTrue(SkikoInternals.redrawerIsDisposedMethod != null || SkikoInternals.redrawerIsDisposedField != null)
		assertFalse(SkikoInternals.isRedrawerDisposed(FakeAwtRedrawer(true))) // not an AWTRedrawer subclass

		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = Any()
		val gpu = WindowGpu(layer, redrawer, GlBinding.Glfw(1L, Thread("test-gl-owner")), Any(), contextField)

		val deadCompositor = WindowCompositor(gpu, org.jetbrains.skiko.SkikoRenderDelegate { _, _, _, _ -> })
		// Force a GPU-like software stand-in is not needed to verify compositor close(false) idempotency and dead-context safety.
		deadCompositor.close(releaseGpuResources = false)
		deadCompositor.close(releaseGpuResources = true)

		val beforeRetained = DeadContextRetainer.sizeForTests()
		val trackingResource = object : AutoCloseable {
			var closed = false
			override fun close() { closed = true }
		}
		DeadContextRetainer.retain(trackingResource)
		assertFalse(trackingResource.closed)
		assertEquals(beforeRetained + 1, DeadContextRetainer.sizeForTests())

		val target = GpuTarget(coreProfile = false)
		target.disposeWithoutContext()

		val multisampled = MultisampledWindow(gpu)
		multisampled.close(releaseGpuResources = false)
	}

	@Test fun windowGpuDisposeReleasesRegisteredPicturesAndLayerPictureSafelyWithoutLiveContext() {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val pictureField = assertNotNull(SkikoInternals.skiaLayerPictureField)
		val layer = SkiaLayer()
		val redrawer = Any()
		val gpu = WindowGpu(layer, redrawer, GlBinding.Glfw(1L, Thread("test-gl-owner")), Any(), contextField)

		// Install a real Skia Picture into SkiaLayer.picture to simulate Skiko's last recorded frame.
		val layerPicture = org.jetbrains.skia.PictureRecorder().use { rec ->
			rec.beginRecording(org.jetbrains.skia.Rect.makeWH(16f, 16f))
			rec.finishRecordingAsPicture()
		}
		val holderCtor = assertNotNull(SkikoInternals.pictureHolderClass)
			.getDeclaredConstructor(org.jetbrains.skia.Picture::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
			.apply { isAccessible = true }
		pictureField.set(layer, holderCtor.newInstance(layerPicture, 16, 16))

		var holderNotified: Boolean? = null
		gpu.registerPictureHolder { releaseGpu -> holderNotified = releaseGpu }

		// Also verify CompositedDraw registers with WindowGpu and retains its recorded Picture when context is dead.
		val composited = io.github.psd2live.ui.views.CompositedDraw(
			gpu = gpu,
			viewId = "test/art",
			order = 0,
			clear = true,
			layer = "test",
			draw = androidx.compose.runtime.mutableStateOf({}),
			enabled = androidx.compose.runtime.mutableStateOf(true),
			origin = androidx.compose.runtime.mutableStateOf(androidx.compose.ui.geometry.Offset.Zero),
			liveVersion = androidx.compose.runtime.mutableStateOf(null),
		)
		composited.start()
		// Record a Picture via paint() directly (software recording canvas, no live GL context).
		org.jetbrains.skia.PictureRecorder().use { targetRec ->
			val targetCanvas = targetRec.beginRecording(org.jetbrains.skia.Rect.makeWH(32f, 32f))
			// Temporarily bypass gpu.valid() check by testing releasePicture + dead-context CompositedDraw.dispose below.
			composited.paint(targetCanvas, androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr,
				androidx.compose.ui.geometry.Size(32f, 32f))
			targetRec.finishRecordingAsPicture().close()
		}

		val beforeRetained = DeadContextRetainer.sizeForTests()
		gpu.dispose()

		assertEquals(false, holderNotified, "Dead-context WindowGpu.dispose must notify picture holders with releaseGpuResources=false")
		assertNull(pictureField.get(layer), "WindowGpu.dispose must clear SkiaLayer.picture before SkiaLayer.dispose runs")
		assertFalse(layerPicture.isClosed, "Dead-context teardown must retain SkiaLayer.picture rather than closing it")
		assertTrue(DeadContextRetainer.sizeForTests() >= beforeRetained + 1, "Dead-context teardown must retain SkiaLayer.picture")

		// Late registration after WindowGpu.dispose must receive releaseGpuResources=false immediately.
		var lateNotified: Boolean? = null
		gpu.registerPictureHolder { lateNotified = it }
		assertEquals(false, lateNotified)

		// releaseGpuManaged on a dead/disposed WindowGpu must retain without calling close().
		val tracking = object : AutoCloseable {
			var closed = false
			override fun close() { closed = true }
		}
		val beforeManual = DeadContextRetainer.sizeForTests()
		gpu.releaseGpuManaged(tracking)
		assertFalse(tracking.closed)
		assertEquals(beforeManual + 1, DeadContextRetainer.sizeForTests())

		// CompositedDraw.dispose() after dead-context WindowGpu.dispose() must complete cleanly without closing a dead-context Picture.
		composited.dispose()
	}

	@Test fun compositedDrawDisposeBeforeWindowGpuDisposeRetainsPictureWhenContextIsDead() {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = Any()
		val gpu = WindowGpu(layer, redrawer, GlBinding.Glfw(1L, Thread("test-gl-owner")), Any(), contextField)

		val recorded = org.jetbrains.skia.PictureRecorder().use { rec ->
			rec.beginRecording(org.jetbrains.skia.Rect.makeWH(24f, 24f))
			rec.finishRecordingAsPicture()
		}
		val composited = io.github.psd2live.ui.views.CompositedDraw(
			gpu = gpu,
			viewId = "test/child-first",
			order = 0,
			clear = true,
			layer = "test",
			draw = androidx.compose.runtime.mutableStateOf({}),
			enabled = androidx.compose.runtime.mutableStateOf(true),
			origin = androidx.compose.runtime.mutableStateOf(androidx.compose.ui.geometry.Offset.Zero),
			liveVersion = androidx.compose.runtime.mutableStateOf(null),
		)
		// Inject a recorded Picture to simulate Compose disposing CompositedCanvas BEFORE DisposableEffect(window) calls disposeWindow.
		val picField = SkikoInternals.findField(composited.javaClass, "picture")
		assertNotNull(picField)
		picField.set(composited, recorded)

		val before = DeadContextRetainer.sizeForTests()
		composited.dispose()
		assertFalse(recorded.isClosed, "CompositedDraw.dispose must not close its Picture when the owning WindowGpu has no live GL context")
		assertEquals(before + 1, DeadContextRetainer.sizeForTests())
		assertNull(picField.get(composited))
	}

	private open class BaseHolder {
		@Suppress("unused")
		private val inheritedField: Int = 42
	}

	private class ChildHolder : BaseHolder()

	@Test fun findFieldWalksSuperclasses() {
		val field = SkikoInternals.findField(ChildHolder::class.java, "inheritedField")
		assertNotNull(field)
		assertEquals(42, field.getInt(ChildHolder()))
	}

	private class LeafRenderDelegate : org.jetbrains.skiko.SkikoRenderDelegate {
		override fun onRender(canvas: org.jetbrains.skia.Canvas, width: Int, height: Int, nanoTime: Long) = Unit
	}

	private abstract class BaseRenderWrapper(
		val delegate: org.jetbrains.skiko.SkikoRenderDelegate,
	) : org.jetbrains.skiko.SkikoRenderDelegate

	@Test fun mediatorLookupWalksSuperclassDelegateFields() {
		val leaf = LeafRenderDelegate()
		val innerWrapper = object : BaseRenderWrapper(leaf) {
			override fun onRender(canvas: org.jetbrains.skia.Canvas, width: Int, height: Int, nanoTime: Long) =
				delegate.onRender(canvas, width, height, nanoTime)
		}
		val outerWrapper = object : org.jetbrains.skiko.SkikoRenderDelegate {
			override fun onRender(canvas: org.jetbrains.skia.Canvas, width: Int, height: Int, nanoTime: Long) =
				innerWrapper.onRender(canvas, width, height, nanoTime)
		}
		val found = SkikoInternals.findWrappedDelegate(outerWrapper, LeafRenderDelegate::class.java.name)
		assertTrue(found === leaf, "Expected superclass-walking delegate search to reach leaf mediator")
	}

	@Test fun zeroSizeTargetDoesNotPoisonMultisampledWindowSamples() {
		val previous = GraphicsSettings.current
		try {
			MultisampledWindow.resetRefusedForTests()
			GraphicsSettings.update(previous.copy(windowAntialiasing = WindowAntialiasing.MSAA_4))
			assertEquals(4, MultisampledWindow.effectiveSamples())

			assertNull(MultisampledWindow.target(null, ImageInfo.makeN32Premul(0, 0), SurfaceProps()))
			assertNull(MultisampledWindow.target(null, ImageInfo.makeN32Premul(128, 0), SurfaceProps()))
			assertNull(MultisampledWindow.target(null, ImageInfo.makeN32Premul(0, 128), SurfaceProps()))
			assertEquals(4, MultisampledWindow.effectiveSamples())
		} finally {
			GraphicsSettings.update(previous)
			MultisampledWindow.resetRefusedForTests()
		}
	}

	@Test fun adaptiveVsyncDoesNotSpinWhenInactiveAndAdaptsWhenActive() {
		val previousOptions = GraphicsSettings.current
		val previousProp = System.getProperty("skiko.vsync.enabled")
		val previousRenderApi = System.getProperty("skiko.renderApi")
		try {
			System.clearProperty("skiko.vsync.enabled")
			GraphicsSettings.applyAtStartup(GraphicsOptions(vsync = VsyncMode.ADAPTIVE))
			assumeTrue(GraphicsSettings.isWindows, "AdaptiveVsync is Windows-only")

			val pacer = AdaptiveVsync { 60 }
			val period = 1_000_000_000L / 60L // ~16.67ms
			var t = 10_000_000_000L
			pacer.frame(t, active = true)
			assertFalse(pacer.free)
			assertTrue(pacer.shouldWaitForVsync(active = true))

			// Late frames while inactive/occluded must NEVER flip free = true.
			repeat(10) {
				t += period * 2
				pacer.frame(t, active = false)
			}
			assertFalse(pacer.free)

			// 3 consecutive late active frames (> 1.5x refresh period) disengage DwmFlush.
			pacer.frame(t, active = true)
			repeat(3) {
				t += period * 2
				pacer.frame(t, active = true)
			}
			assertTrue(pacer.free)
			assertFalse(pacer.shouldWaitForVsync(active = true))

			// 8 consecutive early active frames (< 0.85x refresh period) re-engage DwmFlush.
			repeat(8) {
				t += period / 2
				pacer.frame(t, active = true)
			}
			assertFalse(pacer.free)
			assertTrue(pacer.shouldWaitForVsync(active = true))
		} finally {
			if (previousProp != null) System.setProperty("skiko.vsync.enabled", previousProp)
			else System.clearProperty("skiko.vsync.enabled")
			if (previousRenderApi != null) System.setProperty("skiko.renderApi", previousRenderApi)
			else System.clearProperty("skiko.renderApi")
			GraphicsSettings.update(previousOptions)
		}
	}

	@Test fun renderPreviewBridgePreservesIdentityAndDoesNotPinCollectedWindows() {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		fun makeWindowGpu(): WindowGpu {
			val layer = SkiaLayer()
			val redrawer = Any()
			return WindowGpu(layer, redrawer, GlBinding.Glfw(1L, Thread("test-gl-owner")), Any(), contextField)
		}

		var gpu: WindowGpu? = makeWindowGpu()
		val w1 = assertNotNull(RenderPreviewBridge.wrapWindow(gpu))
		val w2 = assertNotNull(RenderPreviewBridge.wrapWindow(gpu))
		assertSame(w1, w2)

		var resources: GpuResources? = gpu!!.resources
		val r1 = RenderPreviewBridge.wrapResources(resources!!)
		val r2 = RenderPreviewBridge.wrapResources(resources)
		assertSame(r1, r2)

		val refQueue = java.lang.ref.ReferenceQueue<Any>()
		val gpuRef = WeakReference<Any>(gpu, refQueue)
		val resRef = WeakReference<Any>(resources, refQueue)
		gpu = null
		resources = null

		// Keep w1 and r1 strongly reachable: WeakHashMap entries must still allow WindowGpu & GpuResources GC.
		repeat(20) {
			if (gpuRef.get() == null && resRef.get() == null) return@repeat
			System.gc()
			refQueue.remove(25L)
		}
		assertNull(gpuRef.get(), "RenderPreviewBridge.wrappedWindows pinned WindowGpu strongly")
		assertNull(resRef.get(), "RenderPreviewBridge.wrappedResources pinned GpuResources strongly")
		// Wrapper degrades safely after its backing WindowGpu was collected.
		assertFalse(w1.post {})
		assertFalse(r1.coreProfile)
	}

	@Test fun awaitFrameSuspendsInsteadOfSpinningAfterDisposeOnImmediateDispatcher() = runBlocking {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = Any()
		val gpu = WindowGpu(layer, redrawer, GlBinding.Glfw(1L, Thread("test-gl-owner")), Any(), contextField)
		gpu.dispose()

		val iterations = AtomicInteger(0)
		val job = CoroutineScope(Dispatchers.Unconfined).launch {
			while (isActive) {
				gpu.awaitFrame()
				iterations.incrementAndGet()
			}
		}
		try {
			// If awaitFrame() returned synchronously on a disposed WindowGpu, launch(Dispatchers.Unconfined) above
			// would never have returned (infinite spin on the caller thread). Wait deterministically for the first
			// resumed tick across threads (avoiding CI scheduler jitter on loaded runners), then check pacing.
			withTimeout(2_000L) {
				while (iterations.get() < 1) delay(10L)
			}
			val before = iterations.get()
			delay(60L)
			val advanced = iterations.get() - before
			assertTrue(advanced <= 25, "Disposed WindowGpu.awaitFrame must pace via suspension, advanced $advanced iterations in ~60ms")
		} finally {
			job.cancel()
		}
	}

	@Test fun pageTexturesParallelPremultiplyMatchesExactRoundingForArgbAndRgba() {
		// Exceed PARALLEL_PIXEL_THRESHOLD (262_144) to exercise the multi-stripe parallel path.
		val count = 300_000
		val argb = IntArray(count) { i ->
			when (i % 4) {
				0 -> 0x00AABBCC // alpha 0 -> 0
				1 -> 0xFF112233.toInt() // alpha 255 -> unchanged
				2 -> 0x80FF8040.toInt() // alpha 128 -> rounded premul
				else -> 0x40C86432 // alpha 64 -> rounded premul
			}
		}
		val premulArgb = PageTextures.premultiplyArgb(argb, count)
		assertEquals(0, premulArgb[0])
		assertEquals(0xFF112233.toInt(), premulArgb[1])
		// (255*128+127)/255 = 128 (0x80), (128*128+127)/255 = 64 (0x40), (64*128+127)/255 = 32 (0x20)
		assertEquals(0x80804020.toInt(), premulArgb[2])
		// (200*64+127)/255 = 50 (0x32), (100*64+127)/255 = 25 (0x19), (50*64+127)/255 = 13 (0x0D)
		assertEquals(0x4032190D, premulArgb[3])
		assertEquals(premulArgb[2], premulArgb[count - 2])

		val rgba = ByteArray(count * 4)
		for (i in 0 until count) {
			val c = argb[i]
			val o = i * 4
			rgba[o] = (c ushr 16).toByte()
			rgba[o + 1] = (c ushr 8).toByte()
			rgba[o + 2] = c.toByte()
			rgba[o + 3] = (c ushr 24).toByte()
		}
		val premulRgba = PageTextures.premultiplyRgba(rgba, count)
		for (idx in listOf(0, 1, 2, 3, count - 2, count - 1)) {
			val expected = premulArgb[idx]
			val o = idx * 4
			assertEquals((expected ushr 16 and 0xff).toByte(), premulRgba[o])
			assertEquals((expected ushr 8 and 0xff).toByte(), premulRgba[o + 1])
			assertEquals((expected and 0xff).toByte(), premulRgba[o + 2])
			assertEquals((expected ushr 24 and 0xff).toByte(), premulRgba[o + 3])
		}
	}

	@Test fun metalAndDirect3D12WindowBackendsDoNotTouchOpenGlOnLifecycleAndDispose() {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = Any()

		val metalGpu = WindowGpu(layer, redrawer, WindowBackend.MetalBackend(layer, redrawer, Any()), Any(), contextField)
		assertEquals(WindowBackend.GpuApi.METAL, metalGpu.api)
		assertFalse(metalGpu.isOpenGl)
		assertFalse(metalGpu.resources.compatibilityOpenGl)
		assertEquals("Metal", metalGpu.description)
		assertEquals(0L, metalGpu.glContext)
		metalGpu.dispose()

		val d3dGpu = WindowGpu(layer, redrawer, WindowBackend.Direct3D12Backend(layer, redrawer), Any(), contextField)
		assertEquals(WindowBackend.GpuApi.DIRECT3D12, d3dGpu.api)
		assertFalse(d3dGpu.isOpenGl)
		assertFalse(d3dGpu.resources.compatibilityOpenGl)
		assertEquals("Direct3D 12", d3dGpu.description)
		assertEquals(0L, d3dGpu.glContext)

		val wrappedD3d = RenderPreviewBridge.wrapResources(d3dGpu.resources)
		assertFalse(wrappedD3d.compatibilityOpenGl)
		assertFalse(wrappedD3d.coreProfile)
		d3dGpu.dispose()

		io.github.psd2live.format.eval.P2lRuntime.load()?.takeIf { it.gpuSupported }?.createSoftwareGpu()?.use { swDev ->
			val nativeTarget = GpuTarget(coreProfile = false, nativeDevice = swDev)
			nativeTarget.disposeWithoutContext()
			nativeTarget.dispose()
		}
	}

	@Test fun disposeContextHandlerCanvasClearsSurfaceSlotsPreventingDoubleCloseOnInitCanvas() {
		val d3dHandlerCls = assertNotNull(SkikoInternals.direct3DContextHandlerClass)
		val ctor = d3dHandlerCls.getDeclaredConstructor(SkiaLayer::class.java).apply { isAccessible = true }
		val handler = ctor.newInstance(SkiaLayer())
		val surfacesField = assertNotNull(SkikoInternals.findField(d3dHandlerCls, "surfaces"))
		val surfaceField = assertNotNull(SkikoInternals.contextHandlerSurfaceField)
		val canvasField = assertNotNull(SkikoInternals.contextHandlerClass?.let { SkikoInternals.findField(it, "canvas") })
		val disposeMethod = assertNotNull(SkikoInternals.findDeclaredMethod(d3dHandlerCls, "disposeCanvas"))

		@Suppress("UNCHECKED_CAST")
		val surfaces = surfacesField.get(handler) as Array<Any?>
		val s0 = org.jetbrains.skia.Surface.makeRasterN32Premul(16, 16)
		val s1 = org.jetbrains.skia.Surface.makeRasterN32Premul(16, 16)
		surfaces[0] = s0
		surfaces[1] = s1
		surfaceField.set(handler, s0)
		canvasField.set(handler, s0.canvas)

		assertTrue(SkikoInternals.disposeContextHandlerCanvas(handler))
		assertTrue(s0.isClosed)
		assertTrue(s1.isClosed)
		assertEquals(null, surfaces[0])
		assertEquals(null, surfaces[1])
		assertEquals(null, surfaceField.get(handler))
		assertEquals(null, canvasField.get(handler))

		// Subsequent Skiko `Direct3DContextHandler.initCanvas` -> `disposeCanvas()` must NOT double-close!
		disposeMethod.invoke(handler)
	}
}
