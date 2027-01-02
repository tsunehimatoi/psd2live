/**
 * Multi-backend offscreen GPU context tests (Skiko 0.156 graphicapi) and live Windows D3D12 interop/tearing verification.
 */
package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.testing.onEdt
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.ExperimentalSkikoApi
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import org.jetbrains.skiko.graphicapi.DirectXOffscreenContext
import org.jetbrains.skiko.graphicapi.MetalOffscreenContext
import org.jetbrains.skiko.graphicapi.OpenGLOffscreenContext
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSkikoApi::class)
@Tag("integration")
class OffscreenGpuInteropTest {
	private fun verifyOffscreenSkiaRender(context: DirectContext, label: String) {
		val w = 32
		val h = 32
		val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
		val surface = Surface.makeRenderTarget(context, false, info)
		val bitmap = Bitmap().apply { allocPixels(info) }
		val paint = Paint().apply {
			color = 0xFF2288EE.toInt()
			isAntiAlias = false
		}
		try {
			surface.canvas.clear(0xFF102030.toInt())
			surface.canvas.drawRect(Rect.makeXYWH(8f, 8f, 16f, 16f), paint)
			context.flush()
			context.submit(true)
			assertTrue(surface.readPixels(bitmap, 0, 0), "$label: offscreen GPU readPixels failed")
			assertEquals(0xFF102030.toInt(), bitmap.getColor(2, 2), "$label: background pixel mismatch")
			assertEquals(0xFF2288EE.toInt(), bitmap.getColor(16, 16), "$label: foreground pixel mismatch")
		} finally {
			paint.close()
			bitmap.close()
			surface.close()
		}
	}

	@Test
	fun directXOffscreenContextRendersAndReadsBackOnWindows() {
		assumeTrue(GraphicsSettings.isWindows, "DirectXOffscreenContext is Windows-only")
		val ctx = runCatching { DirectXOffscreenContext() }.getOrElse { failure ->
			assumeTrue(false, "Direct3D 12 hardware adapter unavailable: ${failure.message}")
			return
		}
		ctx.use { offscreen ->
			verifyOffscreenSkiaRender(offscreen.directContext, "DirectXOffscreenContext")
		}
	}

	@Test
	fun metalOffscreenContextRendersAndReadsBackOnMacOs() {
		assumeTrue(GraphicsSettings.isMac, "MetalOffscreenContext is macOS-only")
		val ctx = runCatching { MetalOffscreenContext() }.getOrElse { failure ->
			assumeTrue(false, "Metal hardware adapter unavailable: ${failure.message}")
			return
		}
		ctx.use { offscreen ->
			verifyOffscreenSkiaRender(offscreen.directContext, "MetalOffscreenContext")
		}
	}

	@Test
	fun openGlOffscreenContextRendersAndReadsBackWhenAvailable() {
		assumeTrue(!GraphicsSettings.isMac, "macOS uses Metal rather than desktop OpenGL")
		val ctx = runCatching { OpenGLOffscreenContext() }.getOrElse { failure ->
			assumeTrue(false, "OpenGL offscreen context unavailable: ${failure.message}")
			return
		}
		ctx.use { offscreen ->
			verifyOffscreenSkiaRender(offscreen.directContext, "OpenGLOffscreenContext")
		}
	}

	@Test
	fun liveWindowsDirect3DRendererMatchesJniHandlesProbeAndTearingUpgrade() {
		assumeTrue(GraphicsSettings.isWindows && !GraphicsEnvironment.isHeadless(), "Requires interactive Windows desktop")
		val desktopHost = DesktopHostNative.load()
		val runtime = P2lRuntime.load()?.takeIf { it.gpuSupported }
		assumeTrue(desktopHost != null && runtime != null, "Requires built desktop-host and p2l_runtime libraries")

		val prevApi = System.getProperty("skiko.renderApi")
		val prevVsync = System.getProperty("skiko.vsync.enabled")
		val prevLiveResize = System.getProperty("skiko.rendering.windows.direct3DSynchronousLiveResize")
		val prevStartup = GraphicsSettings.startup
		val prevCurrent = GraphicsSettings.current
		var frame: JFrame? = null
		var layer: SkiaLayer? = null
		try {
			System.clearProperty("skiko.renderApi")
			System.clearProperty("skiko.vsync.enabled")
			System.clearProperty("skiko.rendering.windows.direct3DSynchronousLiveResize")
			GraphicsSettings.applyAtStartup(
				GraphicsOptions(
					renderPath = RenderPath.GPU,
					windowsGraphicsApi = WindowsGraphicsApi.DIRECT3D,
					vsync = VsyncMode.OFF,
				),
			)
			val firstFrameLatch = CountDownLatch(1)
			onEdt {
				val skiaLayer = SkiaLayer().apply {
					preferredSize = Dimension(160, 120)
					renderDelegate = SkikoRenderDelegate { canvas, _, _, _ ->
						canvas.clear(0xFF1E1F22.toInt())
						firstFrameLatch.countDown()
					}
				}
				layer = skiaLayer
				frame = JFrame("PSD2Live D3D12 Interop Check").apply {
					isUndecorated = true
					focusableWindowState = false
					contentPane.add(skiaLayer)
					pack()
					setLocation(-2000, -2000)
					isVisible = true
				}
				skiaLayer.needRender()
			}
			assertTrue(firstFrameLatch.await(15, TimeUnit.SECONDS), "SkiaLayer did not render initial Direct3D 12 frame")

			// Wait briefly for Direct3DRenderer to initialize DirectContext, then resolve WindowGpu and trigger a turn.
			val turnLatch = CountDownLatch(1)
			var resolvedGpu: WindowGpu? = null
			var jniHandles: Pair<Long, Long>? = null
			var probedHandles: Pair<Long, Long>? = null
			var rendererSimpleName: String? = null
			var tearingUpgraded = false
			var nativeDescription = ""

			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
			while (System.nanoTime() < deadline && turnLatch.count > 0) {
				onEdt {
					val win = frame ?: return@onEdt
					val skiaLayer = layer ?: return@onEdt
					val renderer = SkikoInternals.rendererOf(skiaLayer) ?: return@onEdt
					rendererSimpleName = renderer.javaClass.simpleName
					val gpu = SkiaGpu.of(win) ?: return@onEdt
					resolvedGpu = gpu
					jniHandles = SkikoInternals.direct3DDeviceAndQueueOf(renderer)
					val dxPtr = SkikoInternals.direct3DDevicePtrOf(renderer)
					val hwnd = SkikoInternals.contentHandleOf(skiaLayer)
					probedHandles = desktopHost!!.probeSkikoD3d12(dxPtr, hwnd)
					val turned = gpu.turn {
						tearingUpgraded = gpu.d3d12TearingEnabled
						nativeDescription = gpu.description
						true
					}
					if (turned == true) {
						turnLatch.countDown()
					} else {
						skiaLayer.needRender()
					}
				}
				if (turnLatch.count > 0) {
					turnLatch.await(50, TimeUnit.MILLISECONDS)
				}
			}

			assertEquals("Direct3DRenderer", rendererSimpleName)
			assertNotNull(resolvedGpu, "WindowGpu must resolve for Direct3DRenderer")
			assertNotNull(jniHandles, "Skiko Direct3DRenderer JNI device/queue getters must succeed")
			assertEquals(
				jniHandles,
				probedHandles,
				"DesktopHostNative.probeSkikoD3d12 must return the exact same (ID3D12Device*, ID3D12CommandQueue*) as Skiko JNI",
			)
			assertEquals(0L, turnLatch.count, "WindowGpu.turn must initialize native D3D12 GPU + overlay cleanly")
			assertTrue(nativeDescription.contains("Direct3D 12"), "Unexpected GPU description: $nativeDescription")
			assertTrue(
				tearingUpgraded,
				"DesktopHostNative.enableSkikoD3d12Tearing must succeed on Skiko 0.156 Direct3DRenderer (VSync=OFF)",
			)
		} finally {
			onEdt {
				frame?.let { SkiaGpu.disposeWindow(it) }
				layer?.dispose()
				frame?.dispose()
			}
			if (prevApi == null) System.clearProperty("skiko.renderApi") else System.setProperty("skiko.renderApi", prevApi)
			if (prevVsync == null) System.clearProperty("skiko.vsync.enabled") else System.setProperty("skiko.vsync.enabled", prevVsync)
			if (prevLiveResize == null) System.clearProperty("skiko.rendering.windows.direct3DSynchronousLiveResize")
			else System.setProperty("skiko.rendering.windows.direct3DSynchronousLiveResize", prevLiveResize)
			if (prevStartup != null) GraphicsSettings.applyAtStartup(prevStartup)
			GraphicsSettings.update(prevCurrent)
		}
	}
}
