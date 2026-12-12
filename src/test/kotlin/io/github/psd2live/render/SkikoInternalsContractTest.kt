package io.github.psd2live.render

import io.github.psd2live.application.RenderPreviewBridge
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.SurfaceProps
import org.jetbrains.skiko.SkiaLayer
import java.lang.ref.WeakReference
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
		val gpu = WindowGpu(layer, redrawer, GlBinding.Wgl(1L, redrawer, null, layer), Any(), contextField)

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
		try {
			System.clearProperty("skiko.vsync.enabled")
			GraphicsSettings.applyAtStartup(GraphicsOptions(vsync = VsyncMode.ADAPTIVE))
			if (!GraphicsSettings.isWindows) return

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
			GraphicsSettings.update(previousOptions)
		}
	}

	@Test fun renderPreviewBridgePreservesIdentityAndDoesNotPinCollectedWindows() {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		fun makeWindowGpu(): WindowGpu {
			val layer = SkiaLayer()
			val redrawer = Any()
			return WindowGpu(layer, redrawer, GlBinding.Wgl(1L, redrawer, null, layer), Any(), contextField)
		}

		var gpu: WindowGpu? = makeWindowGpu()
		val w1 = assertNotNull(RenderPreviewBridge.wrapWindow(gpu))
		val w2 = assertNotNull(RenderPreviewBridge.wrapWindow(gpu))
		assertSame(w1, w2)

		var resources: GpuResources? = gpu!!.resources
		val r1 = RenderPreviewBridge.wrapResources(resources!!)
		val r2 = RenderPreviewBridge.wrapResources(resources)
		assertSame(r1, r2)

		val gpuRef = WeakReference(gpu)
		val resRef = WeakReference(resources)
		gpu = null
		resources = null

		// Keep w1 and r1 strongly reachable: WeakHashMap entries must still allow WindowGpu & GpuResources GC.
		repeat(20) {
			if (gpuRef.get() == null && resRef.get() == null) return@repeat
			System.gc()
			Thread.sleep(25)
		}
		assertNull(gpuRef.get(), "RenderPreviewBridge.wrappedWindows pinned WindowGpu strongly")
		assertNull(resRef.get(), "RenderPreviewBridge.wrappedResources pinned GpuResources strongly")
		// Wrapper degrades safely after its backing WindowGpu was collected.
		assertFalse(w1.post {})
		assertFalse(r1.coreProfile)
	}
}
