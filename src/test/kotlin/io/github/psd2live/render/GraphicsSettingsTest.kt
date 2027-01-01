/**
 * Verifies graphics settings persistence, restart detection, presets, frame-rate caps, and GPU routing.
 */
package io.github.psd2live.render

import io.github.psd2live.core.applyTo
import java.nio.file.Files
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The graphics settings outside a window: stored values read back (and older ones carried over), which changes wait
 * for a restart, presets, frame rate caps, refused antialiasing targets, and how each system is told which card
 * draws and whether its driver threads.
 */
class GraphicsSettingsTest {
	private val intel = GpuDevice("0000:00:02.0", "Intel UHD", GpuDevice.INTEL, "i915", primary = true)
	private val nvidia = GpuDevice("0000:01:00.0", "NVIDIA RTX", GpuDevice.NVIDIA, "nvidia", primary = false)
	private val amd = GpuDevice("0000:03:00.0", "AMD Radeon", GpuDevice.AMD, "amdgpu", primary = false)

	@Test fun choicesReadBackAndUnknownOnesFallBackToTheSystem() {
		for (choice in listOf(GpuChoice.Auto, GpuChoice.HighPerformance, GpuChoice.PowerSaving, GpuChoice.Device("0000:01:00.0")))
			assertEquals(choice, GpuChoice.parse(choice.code))
		assertEquals(GpuChoice.Auto, GpuChoice.parse(null))
		assertEquals(GpuChoice.Auto, GpuChoice.parse("device:"))
		assertEquals(GpuChoice.Auto, GpuChoice.parse("quantum"))
	}

	@Test fun storedSettingsReadBackAndOlderOnesCarryOver() {
		fun stored(vararg pairs: Pair<String, String>) = GraphicsOptions.stored(mapOf(*pairs)::get)
		val defaults = GraphicsOptions()
		assertEquals(VsyncMode.OFF, defaults.vsync)
		assertEquals(FrameRateLimit.DISPLAY, defaults.frameRateLimit)
		assertEquals(BackgroundFrameRate.SAME, defaults.backgroundFrameRate)
		assertFalse(defaults.powerSavingMode)
		assertFalse(defaults.pauseInBackground)
		assertEquals(defaults, stored())
		// Before render paths only the software canvas switch was kept, and vsync was a switch.
		assertEquals(RenderPath.SOFTWARE_CANVAS, stored("software_canvas" to "true").renderPath)
		assertEquals(VsyncMode.ON, stored("vsync" to "true").vsync)
		assertEquals(VsyncMode.OFF, stored("vsync" to "false").vsync)
		// The preview menu's frame rate is the same setting, under its old key.
		assertEquals(FrameRateLimit.FPS_60, stored("preview_frame_rate" to "60").frameRateLimit)
		assertEquals(FrameRateLimit.FPS_240, stored("preview_frame_rate" to "240").frameRateLimit)
		// A stored path or mode wins over the old switch.
		assertEquals(RenderPath.SOFTWARE, stored("render_path" to "SOFTWARE", "software_canvas" to "true").renderPath)
		assertEquals(VsyncMode.ADAPTIVE, stored("vsync_mode" to "ADAPTIVE", "vsync" to "false").vsync)
		// Window antialiasing keeps its sample count; counts not offered, and unknown names, read as the default.
		assertEquals(WindowAntialiasing.COVERAGE, stored("antialiasing_samples" to "0").windowAntialiasing)
		assertEquals(defaults.windowAntialiasing, stored("antialiasing_samples" to "3").windowAntialiasing)
		assertEquals(defaults.canvasAntialiasing, stored("canvas_antialiasing" to "FXAA").canvasAntialiasing)
		// Everything written reads back; retired background rates fall back to the default.
		assertEquals(defaults.backgroundFrameRate, stored("background_frame_rate" to "FPS_10").backgroundFrameRate)
		val everything = GraphicsOptions(RenderPath.SOFTWARE_CANVAS, GpuChoice.Device("0000:01:00.0"), VsyncMode.ON, FrameRateLimit.FPS_60,
			BackgroundFrameRate.FPS_90, powerSavingMode = true, pauseInBackground = true, WindowAntialiasing.MSAA_16, CanvasAntialiasing.SSAA_2X,
			TextureFiltering.ANISOTROPIC_8X, windowCache = false, GpuCacheSize.GB_2, ThreadedGl.ON, performanceOverlay = true)
		assertEquals(everything, GraphicsOptions.stored(everything.toStored()::get))
	}

	@Test fun theRenderApiCardVsyncOffAndDriverThreadingWaitForARestartButTheRestDoesNot() {
		val startup = GraphicsOptions()
		for (live in listOf(startup.copy(windowAntialiasing = WindowAntialiasing.MSAA_8), startup.copy(renderPath = RenderPath.SOFTWARE_CANVAS),
			startup.copy(canvasAntialiasing = CanvasAntialiasing.SSAA_2X), startup.copy(textureFiltering = TextureFiltering.BILINEAR),
			startup.copy(frameRateLimit = FrameRateLimit.FPS_30), startup.copy(windowCache = false), startup.copy(gpuCache = GpuCacheSize.GB_1),
			startup.copy(powerSavingMode = true), startup.copy(pauseInBackground = true)))
			assertFalse(live.needsRestartFrom(startup), "$live")
		for (restart in listOf(startup.copy(renderPath = RenderPath.SOFTWARE), startup.copy(gpu = GpuChoice.PowerSaving),
			startup.copy(vsync = VsyncMode.ON), startup.copy(vsync = VsyncMode.ADAPTIVE), startup.copy(threadedGl = ThreadedGl.OFF)))
			assertTrue(restart.needsRestartFrom(startup), "$restart")

		val startupWithVsync = GraphicsOptions(vsync = VsyncMode.ON)
		assertFalse(startupWithVsync.copy(vsync = VsyncMode.ADAPTIVE).needsRestartFrom(startupWithVsync))
		assertTrue(startupWithVsync.copy(vsync = VsyncMode.OFF).needsRestartFrom(startupWithVsync))
	}

	@Test fun presetsSetTheQualitySettingsAndAnyOtherMixIsCustom() {
		for (preset in QualityPreset.entries - QualityPreset.CUSTOM) assertEquals(preset, QualityPreset.of(preset.applyTo(GraphicsOptions())))
		// The defaults are the high preset; the display settings are not part of any.
		assertEquals(QualityPreset.HIGH, QualityPreset.of(GraphicsOptions(vsync = VsyncMode.ON, frameRateLimit = FrameRateLimit.FPS_30, powerSavingMode = true)))
		val custom = QualityPreset.HIGH.applyTo(GraphicsOptions()).copy(textureFiltering = TextureFiltering.ANISOTROPIC_4X)
		assertEquals(QualityPreset.CUSTOM, QualityPreset.of(custom))
		assertEquals(custom, QualityPreset.CUSTOM.applyTo(custom))
	}

	@Test fun previewsSlowDownInTheBackgroundAndPowerSavingModeButNeverAboveTheLimit() {
		assertEquals(listOf(0, 30, 60, 90, 120, 240), BackgroundFrameRate.entries.map { it.fps })
		try {
			GraphicsSettings.update(GraphicsOptions(frameRateLimit = FrameRateLimit.DISPLAY, backgroundFrameRate = BackgroundFrameRate.FPS_120))
			assertEquals(0, GraphicsSettings.frameRateCap(active = true))
			assertEquals(120, GraphicsSettings.frameRateCap(active = false))
			GraphicsSettings.update(GraphicsOptions(frameRateLimit = FrameRateLimit.FPS_30, backgroundFrameRate = BackgroundFrameRate.SAME))
			assertEquals(30, GraphicsSettings.frameRateCap(active = false))
			GraphicsSettings.update(GraphicsOptions(frameRateLimit = FrameRateLimit.FPS_60, backgroundFrameRate = BackgroundFrameRate.FPS_90))
			assertEquals(60, GraphicsSettings.frameRateCap(active = true))
			assertEquals(60, GraphicsSettings.frameRateCap(active = false))
			GraphicsSettings.update(GraphicsOptions(frameRateLimit = FrameRateLimit.FPS_240, backgroundFrameRate = BackgroundFrameRate.FPS_90))
			assertEquals(240, GraphicsSettings.frameRateCap(active = true))
			assertEquals(90, GraphicsSettings.frameRateCap(active = false))
			GraphicsSettings.update(GraphicsOptions(powerSavingMode = true))
			assertEquals(60, GraphicsSettings.frameRateCap(active = true))
			assertEquals(10, GraphicsSettings.frameRateCap(active = false))
			GraphicsSettings.update(GraphicsOptions(frameRateLimit = FrameRateLimit.FPS_30, backgroundFrameRate = BackgroundFrameRate.FPS_60, powerSavingMode = true))
			assertEquals(30, GraphicsSettings.frameRateCap(active = true))
			assertEquals(10, GraphicsSettings.frameRateCap(active = false))
		} finally {
			GraphicsSettings.update(GraphicsOptions())
		}
	}

	@Test fun aRefusedTargetIsNotTriedAgainAtThatSizeOrAbove() {
		val refused = RefusedQuality()
		assertEquals(TargetQuality(8, 1), refused.limit(TargetQuality(8, 1)))
		refused.refuse(TargetQuality(8, 1))
		assertEquals(TargetQuality.NONE, refused.limit(TargetQuality(8, 1)))
		assertEquals(TargetQuality(4, 1), refused.limit(TargetQuality(4, 1)))
		// Supersampling is refused apart from multisampling.
		assertEquals(TargetQuality(0, 2), refused.limit(TargetQuality(0, 2)))
		refused.refuse(TargetQuality(0, 2))
		assertEquals(TargetQuality.NONE, refused.limit(TargetQuality(0, 2)))
	}

	@Test fun linuxDriversAreToldToThreadOrNot() {
		assertEquals(emptyMap(), GraphicsSettings.threadingEnvironment(ThreadedGl.DEFAULT))
		assertEquals(mapOf("mesa_glthread" to "true", "__GL_THREADED_OPTIMIZATIONS" to "1"), GraphicsSettings.threadingEnvironment(ThreadedGl.ON))
		assertEquals(mapOf("mesa_glthread" to "false", "__GL_THREADED_OPTIMIZATIONS" to "0"), GraphicsSettings.threadingEnvironment(ThreadedGl.OFF))
	}

	@Test fun linuxSendsOpenGlToTheChosenCardAndLeavesTheDefaultOneAlone() {
		val devices = listOf(intel, nvidia, amd)
		assertEquals(emptyMap(), GraphicsDevices.linuxEnvironment(GpuChoice.Auto, devices))
		// The card the system boots on needs nothing set.
		assertEquals(emptyMap(), GraphicsDevices.linuxEnvironment(GpuChoice.Device(intel.id), devices))
		assertEquals(emptyMap(), GraphicsDevices.linuxEnvironment(GpuChoice.PowerSaving, devices))
		// NVIDIA's own driver takes its render offload; Mesa's drivers take DRI_PRIME.
		val offload = mapOf("__NV_PRIME_RENDER_OFFLOAD" to "1", "__GLX_VENDOR_LIBRARY_NAME" to "nvidia")
		assertEquals(offload, GraphicsDevices.linuxEnvironment(GpuChoice.HighPerformance, devices))
		assertEquals(offload, GraphicsDevices.linuxEnvironment(GpuChoice.Device(nvidia.id), devices))
		assertEquals(mapOf("DRI_PRIME" to "pci-0000_03_00_0"), GraphicsDevices.linuxEnvironment(GpuChoice.Device(amd.id), devices))
		// Nouveau is a Mesa driver.
		assertEquals(mapOf("DRI_PRIME" to "pci-0000_01_00_0"), GraphicsDevices.linuxEnvironment(GpuChoice.HighPerformance, listOf(intel, nvidia.copy(driver = "nouveau"))))
		// A card no longer there, or no second card, leaves the system's choice.
		assertEquals(emptyMap(), GraphicsDevices.linuxEnvironment(GpuChoice.Device("0000:09:00.0"), devices))
		assertEquals(emptyMap(), GraphicsDevices.linuxEnvironment(GpuChoice.HighPerformance, listOf(intel)))
	}

	@Test fun windowsTakesItsOwnPreferenceValues() {
		assertEquals("GpuPreference=2;", GraphicsDevices.windowsPreference(GpuChoice.HighPerformance))
		assertEquals("GpuPreference=1;", GraphicsDevices.windowsPreference(GpuChoice.PowerSaving))
		assertNull(GraphicsDevices.windowsPreference(GpuChoice.Auto))
		val winDevices = listOf(
			GpuDevice("8086&0001&11111111", "Integrated GPU", GpuDevice.INTEL, "", primary = true),
			GpuDevice("10DE&0002&22222222", "Discrete GPU", GpuDevice.NVIDIA, "", primary = false),
		)
		// Windows 11 (build >= 22000): SpecificAdapter requires GpuPreference=1073741824 (0x40000000).
		assertEquals(
			"SpecificAdapter=10DE&0002&22222222;GpuPreference=1073741824;",
			GraphicsDevices.windowsPreference(GpuChoice.Device("10DE&0002&22222222"), winDevices, windowsBuild = 22000),
		)
		assertEquals(
			"SpecificAdapter=8086&0001&11111111;GpuPreference=1073741824;",
			GraphicsDevices.windowsPreference(GpuChoice.Device("8086&0001&11111111"), winDevices, windowsBuild = 22621),
		)
		// Windows 10 (build < 22000): falls back to tier preference (1 = integrated, 2 = discrete/unknown).
		assertEquals(
			"GpuPreference=2;",
			GraphicsDevices.windowsPreference(GpuChoice.Device("10DE&0002&22222222"), winDevices, windowsBuild = 19045),
		)
		assertEquals(
			"GpuPreference=1;",
			GraphicsDevices.windowsPreference(GpuChoice.Device("8086&0001&11111111"), winDevices, windowsBuild = 21999),
		)
		assertEquals(
			"GpuPreference=2;",
			GraphicsDevices.windowsPreference(GpuChoice.Device("FFFF&9999&00000000"), winDevices, windowsBuild = 19045),
		)
		if (GraphicsSettings.isWindows) {
			val detected = GraphicsDevices.windowsDevices()
			assertTrue(detected.isNotEmpty(), "Expected DXGI to enumerate at least one hardware GPU on Windows")
		}
	}

	@Test fun lspciNamesCardsByTheirMarketingName() {
		assertEquals("NVIDIA GeForce RTX 4070",
			GraphicsDevices.lspciDeviceName("01:00.0 \"VGA compatible controller\" \"NVIDIA Corporation\" \"AD104 [GeForce RTX 4070]\" -ra1 \"Micro-Star\" \"Device 5136\""))
		assertEquals("Intel UHD Graphics 620", GraphicsDevices.lspciDeviceName("00:02.0 \"VGA compatible controller\" \"Intel Corporation\" \"UHD Graphics 620\""))
		assertNull(GraphicsDevices.lspciDeviceName(""))
	}

	@Test fun linuxCardsAreReadFromSysfs() {
		val root = Files.createTempDirectory("psd2live-graphics-settings")
		try {
			fun pci(address: String, vendor: String, driver: String, bootVga: String?) = root.resolve("devices/$address").also { device ->
				Files.createDirectories(device)
				Files.writeString(device.resolve("vendor"), "$vendor\n")
				bootVga?.let { Files.writeString(device.resolve("boot_vga"), "$it\n") }
				Files.createDirectories(root.resolve("drivers/$driver"))
				Files.createSymbolicLink(device.resolve("driver"), root.resolve("drivers/$driver"))
			}
			val drm = Files.createDirectories(root.resolve("drm"))
			try {
				Files.createDirectories(drm.resolve("card1"))
				Files.createSymbolicLink(drm.resolve("card1/device"), pci("0000:01:00.0", GpuDevice.NVIDIA, "nvidia", "0"))
			} catch (unsupported: Exception) {
				assumeTrue(false, "Symbolic links require privileges on this host: ${unsupported.message}")
			}
			Files.createDirectories(drm.resolve("card0"))
			Files.createSymbolicLink(drm.resolve("card0/device"), pci("0000:00:02.0", GpuDevice.INTEL, "i915", "1"))
			// Connectors are not cards.
			Files.createDirectories(drm.resolve("card0-HDMI-A-1"))
			val devices = GraphicsDevices.linuxDevices(drm.toFile(), names = false)
			assertEquals(listOf("0000:00:02.0", "0000:01:00.0"), devices.map { it.id })
			assertEquals(listOf(true, false), devices.map { it.primary })
			assertEquals(listOf("i915", "nvidia"), devices.map { it.driver })
			assertEquals("NVIDIA (0000:01:00.0)", devices[1].name)
		} finally {
			root.toFile().deleteRecursively()
		}
	}

	@Test fun windowsDefaultsToDirect3D12AndOffersOpenGlOnlyOnX64() {
		val defaults = GraphicsOptions()
		assertEquals(WindowsGraphicsApi.DIRECT3D, defaults.windowsGraphicsApi)
		assertEquals(listOf(WindowsGraphicsApi.DIRECT3D), WindowsGraphicsApi.offered(arm64 = true))
		assertEquals(listOf(WindowsGraphicsApi.DIRECT3D, WindowsGraphicsApi.OPENGL), WindowsGraphicsApi.offered(arm64 = false))

		// Persistence round-trip and restart detection for windowsGraphicsApi
		val glOptions = defaults.copy(windowsGraphicsApi = WindowsGraphicsApi.OPENGL)
		assertEquals(glOptions, GraphicsOptions.stored(glOptions.toStored()::get))
		assertTrue(glOptions.needsRestartFrom(defaults))
		assertFalse(glOptions.needsRestartFrom(glOptions))

		// Platform skiko.renderApi routing
		assertEquals("DIRECT3D", GraphicsSettings.resolveSkikoRenderApi(defaults, windows = true, windowsArm64 = false))
		assertEquals("OPENGL", GraphicsSettings.resolveSkikoRenderApi(glOptions, windows = true, windowsArm64 = false))
		assertEquals("DIRECT3D", GraphicsSettings.resolveSkikoRenderApi(glOptions, windows = true, windowsArm64 = true))
		assertNull(GraphicsSettings.resolveSkikoRenderApi(defaults, windows = false, windowsArm64 = false))
		assertEquals("SOFTWARE", GraphicsSettings.resolveSkikoRenderApi(defaults.copy(renderPath = RenderPath.SOFTWARE), windows = true, windowsArm64 = false))
		assertEquals("SOFTWARE", GraphicsSettings.resolveSkikoRenderApi(defaults.copy(renderPath = RenderPath.SOFTWARE), windows = false, windowsArm64 = false))

		// Skiko Metal & DirectX GPU priority mapping
		assertEquals("discrete", GraphicsSettings.skikoGpuPriorityValue(GpuChoice.HighPerformance))
		assertEquals("integrated", GraphicsSettings.skikoGpuPriorityValue(GpuChoice.PowerSaving))
		assertNull(GraphicsSettings.skikoGpuPriorityValue(GpuChoice.Auto))
		assertNull(GraphicsSettings.skikoGpuPriorityValue(GpuChoice.Device("10DE&0002&22222222")))
	}
}
