/**
 * Cross-platform contract tests for Metal, GLFW OpenGL, Windows VSync, P2lRuntime loading, and recovery persistence.
 */
package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.ui.host.GlfwComposeHost
import io.github.psd2live.ui.state.AppSettings
import org.lwjgl.glfw.GLFW
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cross-platform contract tests for multi-OS GPU/windowing/loader fixes:
 * - macOS Metal `MetalRenderer.drawLock` reflection contract
 * - macOS GLFW OpenGL 3.3 Core + forward-compatible profile hint & HiDPI cursor mapping
 * - Windows `VsyncMode.ON` vs `OFF` startup `skiko.vsync.enabled` contract
 * - `P2lRuntime.locate()` blank property fallthrough and non-poisoning invalid-library `load()`
 * - `AppSettings` startup recovery preserving persisted `RenderPath` across unrelated edits
 */
class MultiPlatformRenderContractTest {
	@Test
	fun metalRendererDrawLockFieldExistsInSkiko() {
		assertNotNull(
			SkikoInternals.metalRendererDrawLockField,
			"Skiko MetalRenderer.drawLock field must be resolved so Metal WindowGpu synchronizes with DispatcherToBlockOn",
		)
	}

	@Test
	fun glfwProfileHintUsesCoreForwardCompatOnMacOsAndCompatElsewhere() {
		val (macProfile, macForwardCompat) = GlfwComposeHost.resolveOpenGlProfileHint(isMac = true)
		assertEquals(GLFW.GLFW_OPENGL_CORE_PROFILE, macProfile)
		assertTrue(macForwardCompat, "macOS OpenGL 3.3 contexts require GLFW_OPENGL_FORWARD_COMPAT")

		val (otherProfile, otherForwardCompat) = GlfwComposeHost.resolveOpenGlProfileHint(isMac = false)
		assertEquals(GLFW.GLFW_OPENGL_COMPAT_PROFILE, otherProfile)
		assertFalse(otherForwardCompat)
	}

	@Test
	fun glfwCursorToFramebufferPxHandlesBothScaledAndPhysicalWindowCoords() {
		// Windows / X11 with GLFW_SCALE_TO_MONITOR: windowSize == framebufferSize (ratio 1.0)
		val (wx, wy) = GlfwComposeHost.cursorToFramebufferPx(
			xpos = 400.0,
			ypos = 300.0,
			windowWidth = 1920,
			windowHeight = 1080,
			framebufferWidth = 1920,
			framebufferHeight = 1080,
		)
		assertEquals(400f, wx)
		assertEquals(300f, wy)

		// macOS Retina / Wayland: framebufferSize == 2x logical windowSize (ratio 2.0)
		val (mx, my) = GlfwComposeHost.cursorToFramebufferPx(
			xpos = 400.0,
			ypos = 300.0,
			windowWidth = 1440,
			windowHeight = 900,
			framebufferWidth = 2880,
			framebufferHeight = 1800,
		)
		assertEquals(800f, mx)
		assertEquals(600f, my)
	}

	@Test
	fun windowsStartupVsyncOnDoesNotDisableSkikoVsync() {
		val prevProp = System.getProperty("skiko.vsync.enabled")
		val prevApi = System.getProperty("skiko.renderApi")
		val prevWinLiveResize = System.getProperty("skiko.rendering.windows.direct3DSynchronousLiveResize")
		val prevMacLiveResize = System.getProperty("skiko.rendering.macos.metalSynchronousLiveResize")
		val prevStartup = GraphicsSettings.startup
		val prevCurrent = GraphicsSettings.current
		try {
			System.clearProperty("skiko.vsync.enabled")
			System.clearProperty("skiko.rendering.windows.direct3DSynchronousLiveResize")
			System.clearProperty("skiko.rendering.macos.metalSynchronousLiveResize")
			GraphicsSettings.applyAtStartup(
				GraphicsOptions(renderPath = RenderPath.GPU, vsync = VsyncMode.ON),
			)
			if (GraphicsSettings.isWindows) {
				assertEquals("true", System.getProperty("skiko.vsync.enabled"))
				assertEquals("true", System.getProperty("skiko.rendering.windows.direct3DSynchronousLiveResize"))
				assertFalse(GraphicsSettings.windowsVsyncManagedByPacer)
			} else if (GraphicsSettings.isMac) {
				assertEquals("true", System.getProperty("skiko.rendering.macos.metalSynchronousLiveResize"))
			}

			System.clearProperty("skiko.vsync.enabled")
			GraphicsSettings.applyAtStartup(
				GraphicsOptions(renderPath = RenderPath.GPU, vsync = VsyncMode.OFF),
			)
			assertEquals("false", System.getProperty("skiko.vsync.enabled"))
			assertFalse(GraphicsSettings.windowsVsyncManagedByPacer)
		} finally {
			if (prevProp == null) System.clearProperty("skiko.vsync.enabled") else System.setProperty("skiko.vsync.enabled", prevProp)
			if (prevApi == null) System.clearProperty("skiko.renderApi") else System.setProperty("skiko.renderApi", prevApi)
			if (prevWinLiveResize == null) System.clearProperty("skiko.rendering.windows.direct3DSynchronousLiveResize")
			else System.setProperty("skiko.rendering.windows.direct3DSynchronousLiveResize", prevWinLiveResize)
			if (prevMacLiveResize == null) System.clearProperty("skiko.rendering.macos.metalSynchronousLiveResize")
			else System.setProperty("skiko.rendering.macos.metalSynchronousLiveResize", prevMacLiveResize)
			if (prevStartup != null) GraphicsSettings.applyAtStartup(prevStartup)
			GraphicsSettings.update(prevCurrent)
		}
	}

	@Test
	fun p2lRuntimeLocateIgnoresBlankPropertyAndLoadDoesNotPoisonOnBadFile() {
		val prevLibProp = System.getProperty("psd2live.runtime.library")
		val tempDir = Files.createTempDirectory("p2l-bad-runtime-test").toFile()
		try {
			val fakeLib = File(tempDir, "not_a_real_library.bin").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
			assertNull(P2lRuntime.load(fakeLib), "Loading a non-native file must return null cleanly")

			// Blank system property must not short-circuit locate().
			System.setProperty("psd2live.runtime.library", "   ")
			// Subsequent load of real runtime (when present) must still succeed without PrimaryBindings poisoning.
			val located = P2lRuntime.locate()
			if (located != null) {
				assertNotNull(P2lRuntime.load(located), "Valid runtime load must still succeed after an invalid load attempt")
			}
		} finally {
			if (prevLibProp == null) System.clearProperty("psd2live.runtime.library")
			else System.setProperty("psd2live.runtime.library", prevLibProp)
			tempDir.deleteRecursively()
		}
	}

	@Test
	fun appSettingsRecoveryPreservesPersistedRenderPathOnUnrelatedGraphicsEdit() {
		val saved = AppSettings.graphics
		try {
			val baseline = saved.copy(renderPath = RenderPath.GPU, windowCache = true, performanceOverlay = false)
			AppSettings.graphics = baseline
			// Simulate session-only startup recovery lowering renderPath to SOFTWARE.
			val baselineField = AppSettings::class.java.getDeclaredField("recoveryPersistedBaseline").apply { isAccessible = true }
			val snapField = AppSettings::class.java.getDeclaredField("recoverySessionSnapshot").apply { isAccessible = true }
			val stateField = AppSettings::class.java.getDeclaredField("graphicsState").apply { isAccessible = true }
			@Suppress("UNCHECKED_CAST")
			val state = stateField.get(AppSettings) as kotlinx.coroutines.flow.MutableStateFlow<GraphicsOptions>
			val recoveryOptions = baseline.copy(renderPath = RenderPath.SOFTWARE, windowCache = false)
			baselineField.set(AppSettings, baseline)
			snapField.set(AppSettings, recoveryOptions)
			state.value = recoveryOptions

			// User toggles an unrelated setting (performanceOverlay) while in safe mode.
			AppSettings.graphics = recoveryOptions.copy(performanceOverlay = true)

			// Active session stays on safe mode, but persisted preferences keep RenderPath.GPU & windowCache=true!
			assertEquals(RenderPath.SOFTWARE, AppSettings.graphics.renderPath)
			assertTrue(AppSettings.graphics.performanceOverlay)
			val prefs = AppSettings::class.java
				.getDeclaredMethod("getPreferences")
				.apply { isAccessible = true }
				.invoke(AppSettings) as java.util.prefs.Preferences
			val reloaded = GraphicsOptions.stored { key -> prefs.get(key, null) }
			assertEquals(RenderPath.GPU, reloaded.renderPath, "Unrelated setting edit must not overwrite persisted GPU renderPath")
			assertTrue(reloaded.windowCache, "Unrelated setting edit must not overwrite persisted windowCache")
			assertTrue(reloaded.performanceOverlay)
		} finally {
			AppSettings::class.java.getDeclaredField("recoveryPersistedBaseline").apply { isAccessible = true }.set(AppSettings, null)
			AppSettings::class.java.getDeclaredField("recoverySessionSnapshot").apply { isAccessible = true }.set(AppSettings, null)
			AppSettings.graphics = saved
		}
	}
}
