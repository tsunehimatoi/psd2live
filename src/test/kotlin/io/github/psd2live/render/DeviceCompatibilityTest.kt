/**
 * Verifies graphics startup crash recovery, live-process sentinel handling, noexec LWJGL extraction
 * redirection, OpenGL capability/failure classification, and single-shot p2lrt renderer error latching.
 */
package io.github.psd2live.render

import io.github.psd2live.core.*
import io.github.psd2live.document.*
import io.github.psd2live.rig.model.*
import io.github.psd2live.util.PresentationFrame
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceCompatibilityTest {
	private fun withPreferences(block: (Preferences) -> Unit) {
		val preferences = Preferences.userRoot().node("io.github.psd2live.tests/graphics-compat-${UUID.randomUUID()}")
		try {
			block(preferences)
		} finally {
			preferences.removeNode()
			preferences.flush()
		}
	}

	@Test
	fun cleanGraphicsStartupDisarmsSentinelWithoutDowngrading() = withPreferences { preferences ->
		val first = GraphicsStartupRecovery(preferences)
		val outcome1 = first.begin()
		assertEquals(GraphicsStartupRecovery.Step.NONE, outcome1.step)
		assertEquals(RenderPath.GPU, outcome1.options.renderPath)
		assertEquals(WindowAntialiasing.COVERAGE, outcome1.options.windowAntialiasing)
		assertTrue(preferences.getBoolean(GraphicsStartupRecovery.KEY_PENDING, false))
		first.finish()
		assertFalse(preferences.getBoolean(GraphicsStartupRecovery.KEY_PENDING, true))
		assertEquals(0, preferences.getInt(GraphicsStartupRecovery.KEY_FAILURES, -1))

		val second = GraphicsStartupRecovery(preferences)
		val outcome2 = second.begin()
		assertEquals(GraphicsStartupRecovery.Step.NONE, outcome2.step)
		assertEquals(RenderPath.GPU, outcome2.options.renderPath)
		assertEquals(WindowAntialiasing.COVERAGE, outcome2.options.windowAntialiasing)
		second.finish()
	}

	@Test
	fun consecutiveInterruptedStartupsDegradeFromMsaaGpuToSafeOpenGlThenSoftware() = withPreferences { preferences ->
		// Launch 1 crashes natively during initial MSAA / WindowCompositor render (finish() never runs).
		val launch1 = GraphicsStartupRecovery(preferences)
		val out1 = launch1.begin()
		assertEquals(GraphicsStartupRecovery.Step.NONE, out1.step)
		assertEquals(RenderPath.GPU, out1.options.renderPath)

		// Launch 2 detects pending marker -> Stage 1: safe OpenGL window without MSAA, WindowCompositor, or GPU canvas.
		val launch2 = GraphicsStartupRecovery(preferences)
		val out2 = launch2.begin()
		assertEquals(GraphicsStartupRecovery.Step.SAFE_OPENGL, out2.step)
		assertEquals(RenderPath.SOFTWARE_CANVAS, out2.options.renderPath)
		assertEquals(WindowAntialiasing.COVERAGE, out2.options.windowAntialiasing)
		assertEquals(CanvasAntialiasing.OFF, out2.options.canvasAntialiasing)
		assertFalse(out2.options.windowCache)
		assertTrue(preferences.getBoolean(GraphicsStartupRecovery.KEY_PENDING, false))
		assertEquals(1, preferences.getInt(GraphicsStartupRecovery.KEY_FAILURES, 0))
		// Recovery must stay session-only and never overwrite the user's stored preferences on disk.
		val storedAfterStage1 = GraphicsOptions.stored { key -> preferences.get(key, null) }
		assertEquals(RenderPath.GPU, storedAfterStage1.renderPath)
		assertTrue(storedAfterStage1.windowCache)

		// Launch 2 ALSO crashes natively (e.g. wglCreateContext/glXCreateContext segfaults in the driver itself).
		// Launch 3 escalates to Stage 2: full software rendering (skiko.renderApi=SOFTWARE) for this session only.
		val launch3 = GraphicsStartupRecovery(preferences)
		val out3 = launch3.begin()
		assertEquals(GraphicsStartupRecovery.Step.SOFTWARE, out3.step)
		assertEquals(RenderPath.SOFTWARE, out3.options.renderPath)
		assertEquals(WindowAntialiasing.COVERAGE, out3.options.windowAntialiasing)
		assertEquals(CanvasAntialiasing.OFF, out3.options.canvasAntialiasing)
		assertFalse(out3.options.windowCache)
		assertFalse(preferences.getBoolean(GraphicsStartupRecovery.KEY_PENDING, true))
		assertEquals(0, preferences.getInt(GraphicsStartupRecovery.KEY_FAILURES, -1))
		val storedAfterStage2 = GraphicsOptions.stored { key -> preferences.get(key, null) }
		assertEquals(RenderPath.GPU, storedAfterStage2.renderPath)
		assertTrue(storedAfterStage2.windowCache)

		// Subsequent normal launch after recovery clears markers resumes the user's stored GPU settings.
		val launch4 = GraphicsStartupRecovery(preferences)
		val out4 = launch4.begin()
		assertEquals(GraphicsStartupRecovery.Step.NONE, out4.step)
		assertEquals(RenderPath.GPU, out4.options.renderPath)
		assertTrue(out4.options.windowCache)
		launch4.finish()
	}

	@Test
	fun interruptedSafeOpenGlEscalatesDirectlyToSoftware() = withPreferences { preferences ->
		val safeOpenGl = GraphicsStartupRecovery.safeOpenGl(GraphicsOptions())
		for ((k, v) in safeOpenGl.toStored()) preferences.put(k, v)
		val launch1 = GraphicsStartupRecovery(preferences)
		assertEquals(GraphicsStartupRecovery.Step.NONE, launch1.begin().step)

		// Already running without MSAA/compositor/GPU-canvas and still crashed -> skip redundant Stage 1, go to SOFTWARE.
		val launch2 = GraphicsStartupRecovery(preferences)
		val out2 = launch2.begin()
		assertEquals(GraphicsStartupRecovery.Step.SOFTWARE, out2.step)
		assertEquals(RenderPath.SOFTWARE, out2.options.renderPath)
	}

	@Test
	fun concurrentLiveProcessDoesNotTriggerStartupRecoveryOrClearOwnerMarker() = withPreferences { preferences ->
		val alivePids = mutableSetOf(1001L, 2002L)
		val first = GraphicsStartupRecovery(preferences, currentPid = 1001L, isPidAlive = { it in alivePids })
		val out1 = first.begin()
		assertEquals(GraphicsStartupRecovery.Step.NONE, out1.step)
		assertEquals(RenderPath.GPU, out1.options.renderPath)
		assertTrue(out1.options.windowCache)

		// Second instance launches while PID 1001 is still alive -> must NOT downgrade global prefs.
		val second = GraphicsStartupRecovery(preferences, currentPid = 2002L, isPidAlive = { it in alivePids })
		val out2 = second.begin()
		assertEquals(GraphicsStartupRecovery.Step.NONE, out2.step)
		assertEquals(RenderPath.GPU, out2.options.renderPath)
		assertTrue(out2.options.windowCache)
		assertTrue(preferences.getBoolean(GraphicsStartupRecovery.KEY_PENDING, false))
		assertEquals(1001L, preferences.getLong(GraphicsStartupRecovery.KEY_PENDING_PID, -1L))

		// Second instance finishing must not prematurely disarm PID 1001's marker.
		second.finish()
		assertTrue(preferences.getBoolean(GraphicsStartupRecovery.KEY_PENDING, false))
		assertEquals(1001L, preferences.getLong(GraphicsStartupRecovery.KEY_PENDING_PID, -1L))

		// First instance actually dies natively -> third instance now detects dead PID and degrades to SAFE_OPENGL.
		alivePids.remove(1001L)
		val third = GraphicsStartupRecovery(preferences, currentPid = 3003L, isPidAlive = { it in alivePids })
		val out3 = third.begin()
		assertEquals(GraphicsStartupRecovery.Step.SAFE_OPENGL, out3.step)
		assertEquals(RenderPath.SOFTWARE_CANVAS, out3.options.renderPath)
		assertEquals(3003L, preferences.getLong(GraphicsStartupRecovery.KEY_PENDING_PID, -1L))
		third.finish()
		assertFalse(preferences.getBoolean(GraphicsStartupRecovery.KEY_PENDING, true))
	}

	@Test
	fun nativeLibraryPathsRedirectsLwjglWhenTmpIsMountedNoExec() {
		val prop = "org.lwjgl.system.SharedLibraryExtractPath"
		val oldProp = System.getProperty(prop)
		val tempHome = Files.createTempDirectory("psd2live-home-compat-")
		val tempTmp = Files.createTempDirectory("psd2live-tmp-compat-").toAbsolutePath().normalize()
		try {
			System.clearProperty(prop)
			val normalMounts = """
				/dev/sda1 / ext4 rw,relatime 0 0
				tmpfs ${tempTmp.toString().replace('\\', '/')} tmpfs rw,nosuid,nodev 0 0
			""".trimIndent()
			assertFalse(NativeLibraryPaths.isMountNoExec(tempTmp, normalMounts))
			assertNull(NativeLibraryPaths.configureBeforeGraphics(isLinux = true, mountsText = normalMounts, tmpDir = tempTmp, homeDir = tempHome))
			assertNull(System.getProperty(prop))

			val noExecMounts = """
				/dev/sda1 / ext4 rw,relatime 0 0
				tmpfs ${tempTmp.toString().replace('\\', '/').replace(" ", "\\040")} tmpfs rw,nosuid,nodev,noexec,relatime 0 0
			""".trimIndent()
			assertTrue(NativeLibraryPaths.isMountNoExec(tempTmp.resolve("lwjgl_user"), noExecMounts))
			val fallback = NativeLibraryPaths.configureBeforeGraphics(isLinux = true, mountsText = noExecMounts, tmpDir = tempTmp, homeDir = tempHome)
			assertNotNull(fallback)
			assertTrue(Files.isDirectory(fallback))
			assertEquals(fallback.toAbsolutePath().normalize().toString(), System.getProperty(prop))
		} finally {
			if (oldProp == null) System.clearProperty(prop) else System.setProperty(prop, oldProp)
			tempHome.toFile().deleteRecursively()
			tempTmp.toFile().deleteRecursively()
		}
	}

	@Test
	fun openGlCapabilityGateAndLinkageErrorClassification() {
		assertFalse(supportsGpuCanvasCapabilities(openGl33 = false))
		assertTrue(supportsGpuCanvasCapabilities(openGl33 = true))

		assertTrue(CanvasGpu.isFatalGpuFailure(UnsatisfiedLinkError("failed to map segment from shared object")))
		assertTrue(CanvasGpu.isFatalGpuFailure(NoClassDefFoundError("Could not initialize class org.lwjgl.opengl.GL")))
		assertTrue(CanvasGpu.isFatalGpuFailure(IllegalStateException("Shader compile failed: #version 330 unsupported")))
		assertFalse(CanvasGpu.isFatalGpuFailure(IllegalStateException("Texture 8192 x 8192 upload failed: GL error 0x505")))
		assertFalse(CanvasGpu.isFatalGpuFailure(IllegalStateException("Render target 8192 x 8192 failed: out of memory")))
	}

	@Test
	fun p2lrtPreviewSessionLatchesRendererInitFailureInsteadOfRetryingEveryFrame() {
		assumeTrue(P2lrtPreviewSession.runtimeAvailable, "Native p2lrt runtime unavailable")
		val previousFactory = PreviewRenderHost.p2lrtRendererFactory
		val factoryCalls = AtomicInteger(0)
		val statuses = CopyOnWriteArrayList<String?>()
		val readyLatch = CountDownLatch(1)
		val errorLatch = CountDownLatch(1)
		val services = HashMap<Any, AutoCloseable>()
		val fakeResources = object : PreviewGpuResources {
			override val coreProfile: Boolean = false
			@Suppress("UNCHECKED_CAST")
			override fun <T : AutoCloseable> service(key: Any, factory: () -> T): T = services.getOrPut(key, factory) as T
			override fun closeService(key: Any) { services.remove(key)?.close() }
			override fun release(viewId: String) {}
			override fun render(
				viewId: String,
				width: Int,
				height: Int,
				bottomUp: Boolean,
				useCanvasAntialiasing: Boolean,
				presentation: PresentationFrame?,
				draw: (Int, Int, Int) -> Unit,
			): Boolean {
				draw(1, 1, 0)
				return true
			}
		}
		val fakeGpu = object : PreviewWindowGpu {
			override fun post(task: (PreviewGpuResources) -> Unit): Boolean {
				task(fakeResources)
				return true
			}
		}
		try {
			PreviewRenderHost.p2lrtRendererFactory = {
				factoryCalls.incrementAndGet()
				throw UnsatisfiedLinkError("GLSL #version 150 / native GL unavailable")
			}
			P2lrtPreviewSession(
				onFrame = {},
				onStatus = { status ->
					statuses += status
					if (status == "ready") readyLatch.countDown()
					if (status != null && status.contains("#version 150")) errorLatch.countDown()
				},
			).use { session ->
				session.load(minimalPreviewModel())
				assertTrue(readyLatch.await(10, TimeUnit.SECONDS), "Expected p2lrt compile ready, got $statuses")
				val req = PreviewRenderRequest(
					width = 64,
					height = 64,
					scale = 1f,
					offsetX = 0f,
					offsetY = 0f,
					deltaTime = 0.016f,
					pointerX = 0f,
					pointerY = 0f,
					animationEnabled = false,
					parameterOverrides = emptyMap(),
					gpu = fakeGpu,
				)
				repeat(5) { session.render(req) }
				SwingUtilities.invokeAndWait { }
				assertTrue(errorLatch.await(5, TimeUnit.SECONDS), "Expected renderer failure status, got $statuses")
				assertEquals(1, factoryCalls.get(), "Broken GL driver must only probe renderer factory once per context")
			}
		} finally {
			PreviewRenderHost.p2lrtRendererFactory = previousFactory
		}
	}

	private fun minimalPreviewModel(): RigPreviewModel {
		val mesh = DrawableMesh(
			floatArrayOf(0f, 0f, 16f, 0f, 0f, 16f, 16f, 16f),
			floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
			intArrayOf(0, 1, 2, 1, 3, 2),
		)
		val drawable = Drawable(
			DrawableId("quad"), "Quad", null, BlendMode.Normal, emptyList(), mesh, null,
			drawOrder = 500f, opacity = 1f, texturePage = 0,
		)
		val page = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB).apply {
			for (y in 0 until 4) for (x in 0 until 4) setRGB(x, y, 0xffffffff.toInt())
		}
		val model = PuppetModel(
			listOf(Parameter(ParameterId("ParamAngleX"), "Angle X", -30f, 30f, 0f)),
			emptyList(),
			emptyList(),
			listOf(drawable),
			listOf(OrgChild.Drawable(drawable.id)),
			null,
			canvasWidth = 16f,
			canvasHeight = 16f,
		).withDerivedRenderRoot()
		val bounds = Bounds(0f, 0f, 16f, 16f)
		val analysis = PipelineAnalysis(
			WorkspaceSourceArt(16, 16, emptyList(), emptyList()),
			emptyList(),
			RigAnchors(bounds, bounds, bounds, 8f, 8f, 8f, 12f, 12f, 14f),
			emptyList(),
			page,
		)
		return RigPreviewModel(
			analysis,
			PackedAtlas(listOf(io.github.psd2live.core.AtlasPage(page)), emptyMap()),
			BuiltRig(model, emptyMap(), emptyMap(), emptyMap(), 8f, 8f, 8f, 8f, emptyList()),
			PipelineConfig(),
			CubismRuntimeBundle.deferred { error("unused") },
		)
	}
}
