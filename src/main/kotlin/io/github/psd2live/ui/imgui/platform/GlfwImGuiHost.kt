package io.github.psd2live.ui.imgui.platform

import imgui.ImGui
import imgui.flag.ImGuiConfigFlags
import imgui.gl3.ImGuiImplGl3
import imgui.glfw.ImGuiImplGlfw
import org.lwjgl.glfw.Callbacks
import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWDropCallback
import org.lwjgl.glfw.GLFWErrorCallback
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL33C
import org.lwjgl.system.MemoryUtil
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Pure idle-sleep decision state machine for the 6-phase GLFW loop.
 * Keeps active rendering smooth when input, animations, physics, or async work are running,
 * and drops to `glfwWaitEventsTimeout` after [idleThresholdMs] of inactivity (< 1% idle CPU).
 */
class IdlePacer(
	private val idleThresholdMs: Long = 500L,
	private val waitTimeoutSec: Double = 0.5,
) {
	private var lastActiveMs: Long = 0L

	fun markActive(nowMs: Long) {
		lastActiveMs = nowMs
	}

	/**
	 * Decides whether the upcoming frame may block in `glfwWaitEventsTimeout` and returns the timeout
	 * in seconds, or `0.0` when immediate `glfwPollEvents()` is required.
	 */
	fun pollOrWaitTimeoutSec(
		nowMs: Long,
		hasActiveAnimation: Boolean,
		hasActiveInteraction: Boolean,
		hasPendingAsyncWork: Boolean,
	): Double {
		if (hasActiveAnimation || hasActiveInteraction || hasPendingAsyncWork) {
			lastActiveMs = nowMs
			return 0.0
		}
		if (lastActiveMs == 0L) {
			lastActiveMs = nowMs
			return 0.0
		}
		return if (nowMs - lastActiveMs >= idleThresholdMs) waitTimeoutSec else 0.0
	}
}

/** Configuration for creating the GLFW + OpenGL 3.3 Core + ImGui host window. */
data class WindowHostConfig(
	val title: String = "PSD2Live",
	val width: Int = 1440,
	val height: Int = 900,
	val minWidth: Int = 720,
	val minHeight: Int = 480,
	val decorated: Boolean = false,
	val transparentFramebuffer: Boolean = false,
	val enableViewports: Boolean = true,
	val enableDocking: Boolean = true,
	val vsync: Boolean = true,
	val iniFileName: String? = null,
)

/**
 * Deterministic 6-phase GLFW + OpenGL 3.3 Core + Dear ImGui host loop:
 * 1. `PollEvents` (with automatic [IdlePacer] `glfwWaitEventsTimeout` idle sleep)
 * 2. `DrainAsyncResults`
 * 3. `StepEvaluation(dt)`
 * 4. `RenderViewportsToFBO`
 * 5. `RenderImGuiFrame` (with `io.fontGlobalScale = 1.0f` enforced)
 * 6. `PresentAndPace` (plus Multi-Viewport `updatePlatformWindows` / `renderPlatformWindowsDefault`)
 */
class GlfwImGuiHost(
	private val config: WindowHostConfig = WindowHostConfig(),
) : AutoCloseable {

	var glfwWindow: Long = 0L
		private set

	val fboRegistry = ViewportFboRegistry()
	val imeBridge = PlatformImeBridge()
	val interactiveRects = InteractiveRectRegistry()
	val idlePacer = IdlePacer()

	lateinit var modeController: WindowModeController
		private set
	lateinit var titleBarSupport: CustomTitleBarSupport
		private set

	private val imGuiGlfw = ImGuiImplGlfw()
	private val imGuiGl3 = ImGuiImplGl3()
	private val mainThreadTasks = ConcurrentLinkedQueue<() -> Unit>()
	private var errorCallback: GLFWErrorCallback? = null
	private var dropCallback: GLFWDropCallback? = null

	var contentScaleX: Float = 1.0f
		private set
	var contentScaleY: Float = 1.0f
		private set
	var framebufferWidth: Int = config.width
		private set
	var framebufferHeight: Int = config.height
		private set

	var onFilesDropped: ((List<String>) -> Unit)? = null
	var onContentScaleChanged: ((scaleX: Float, scaleY: Float) -> Unit)? = null

	private var darkTheme: Boolean = true
	private var initialized = false

	/** Enqueues work from any background thread to run during Phase 2 (`DrainAsyncResults`). */
	fun postToMainThread(task: () -> Unit) {
		mainThreadTasks.add(task)
		if (glfwWindow != 0L) {
			GLFW.glfwPostEmptyEvent()
		}
	}

	/** Reads the system clipboard text through GLFW. */
	fun getClipboardText(): String? =
		if (glfwWindow != 0L) GLFW.glfwGetClipboardString(glfwWindow) else null

	/** Writes text to the system clipboard through GLFW. */
	fun setClipboardText(text: String) {
		if (glfwWindow != 0L) GLFW.glfwSetClipboardString(glfwWindow, text)
	}

	fun setDarkTheme(dark: Boolean) {
		darkTheme = dark
		if (::titleBarSupport.isInitialized) {
			titleBarSupport.setDarkTheme(dark)
		}
	}

	/** Rebuilds the OpenGL font atlas texture cleanly after `FontManager` updates fonts. */
	fun rebuildFontsTexture() {
		imGuiGl3.destroyFontsTexture()
		imGuiGl3.createFontsTexture()
	}

	/** Creates the GLFW window, OpenGL 3.3 Core context, Dear ImGui context, and platform hooks. */
	fun init(onFontsInit: (() -> Unit)? = null) {
		check(!initialized) { "GlfwImGuiHost already initialized" }
		errorCallback = GLFWErrorCallback.createPrint(System.err).also { it.set() }
		check(GLFW.glfwInit()) { "Failed to initialize GLFW" }

		GLFW.glfwDefaultWindowHints()
		GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 3)
		GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 3)
		GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE)
		if (HostPlatform.current == HostPlatform.MACOS) {
			GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_FORWARD_COMPAT, GLFW.GLFW_TRUE)
		}
		GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE)
		GLFW.glfwWindowHint(GLFW.GLFW_RESIZABLE, GLFW.GLFW_TRUE)
		GLFW.glfwWindowHint(
			GLFW.GLFW_DECORATED,
			if (config.decorated) GLFW.GLFW_TRUE else GLFW.GLFW_FALSE,
		)
		if (config.transparentFramebuffer) {
			GLFW.glfwWindowHint(GLFW.GLFW_TRANSPARENT_FRAMEBUFFER, GLFW.GLFW_TRUE)
		}

		glfwWindow = GLFW.glfwCreateWindow(config.width, config.height, config.title, MemoryUtil.NULL, MemoryUtil.NULL)
		check(glfwWindow != MemoryUtil.NULL) { "Failed to create GLFW window" }

		GLFW.glfwSetWindowSizeLimits(glfwWindow, config.minWidth, config.minHeight, GLFW.GLFW_DONT_CARE, GLFW.GLFW_DONT_CARE)
		GLFW.glfwMakeContextCurrent(glfwWindow)
		GLFW.glfwSwapInterval(if (config.vsync) 1 else 0)
		GL.createCapabilities()

		refreshMetrics()
		modeController = WindowModeController(glfwWindow, config.width, config.height)
		titleBarSupport = CustomTitleBarSupport(glfwWindow, interactiveRects, modeController)
		titleBarSupport.install(darkTheme)

		// Center initial window inside primary monitor workarea
		val monitor = modeController.activeMonitorHandle()
		if (monitor != 0L) {
			val workArea = WindowModeController.monitorWorkArea(monitor)
			val initial = WindowPlacementMath.fitWindowedBounds(config.width, config.height, null, null, workArea)
			GLFW.glfwSetWindowPos(glfwWindow, initial.x, initial.y)
			GLFW.glfwSetWindowSize(glfwWindow, initial.width, initial.height)
			modeController.captureWindowedBounds()
		}

		ImGui.createContext()
		val io = ImGui.getIO()
		io.iniFilename = config.iniFileName
		io.fontGlobalScale = 1.0f
		var flags = io.configFlags or ImGuiConfigFlags.NavEnableKeyboard
		if (config.enableDocking) flags = flags or ImGuiConfigFlags.DockingEnable
		if (config.enableViewports) flags = flags or ImGuiConfigFlags.ViewportsEnable
		io.configFlags = flags

		onFontsInit?.invoke()

		imGuiGlfw.init(glfwWindow, true)
		imGuiGl3.init("#version 330 core")

		installGlfwCallbacks()
		GLFW.glfwShowWindow(glfwWindow)
		idlePacer.markActive(System.currentTimeMillis())
		initialized = true
	}

	private fun installGlfwCallbacks() {
		GLFW.glfwSetWindowContentScaleCallback(glfwWindow) { _, xScale, yScale ->
			contentScaleX = xScale.coerceAtLeast(0.5f)
			contentScaleY = yScale.coerceAtLeast(0.5f)
			idlePacer.markActive(System.currentTimeMillis())
			onContentScaleChanged?.invoke(contentScaleX, contentScaleY)
		}
		GLFW.glfwSetFramebufferSizeCallback(glfwWindow) { _, w, h ->
			framebufferWidth = w.coerceAtLeast(1)
			framebufferHeight = h.coerceAtLeast(1)
			idlePacer.markActive(System.currentTimeMillis())
		}
		dropCallback = GLFWDropCallback.create { _, count, names ->
			val paths = ArrayList<String>(count)
			for (i in 0 until count) {
				paths += GLFWDropCallback.getName(names, i)
			}
			idlePacer.markActive(System.currentTimeMillis())
			onFilesDropped?.invoke(paths)
		}
		GLFW.glfwSetDropCallback(glfwWindow, dropCallback)
	}

	private fun refreshMetrics() {
		val sx = FloatArray(1)
		val sy = FloatArray(1)
		GLFW.glfwGetWindowContentScale(glfwWindow, sx, sy)
		contentScaleX = sx[0].coerceAtLeast(0.5f)
		contentScaleY = sy[0].coerceAtLeast(0.5f)
		val fw = IntArray(1)
		val fh = IntArray(1)
		GLFW.glfwGetFramebufferSize(glfwWindow, fw, fh)
		framebufferWidth = fw[0].coerceAtLeast(1)
		framebufferHeight = fh[0].coerceAtLeast(1)
	}

	/**
	 * Executes the deterministic 6-phase main loop until the window closes.
	 */
	fun runLoop(
		clearR: Float = 0.118f,
		clearG: Float = 0.122f,
		clearB: Float = 0.133f,
		hasActiveAnimation: () -> Boolean = { false },
		onStepEvaluation: (dtSeconds: Float) -> Unit = {},
		onRenderFboViewports: () -> Unit = {},
		onRenderUi: () -> Unit,
	) {
		check(initialized) { "Call init() before runLoop()" }
		var lastTimeNs = System.nanoTime()

		while (!GLFW.glfwWindowShouldClose(glfwWindow)) {
			// Phase 1: PollEvents (with idle sleep when inactive)
			val nowMs = System.currentTimeMillis()
			val io = ImGui.getIO()
			val interacting = io.wantCaptureMouse && (ImGui.isAnyMouseDown() || ImGui.isAnyItemActive())
			val timeoutSec = idlePacer.pollOrWaitTimeoutSec(
				nowMs = nowMs,
				hasActiveAnimation = hasActiveAnimation(),
				hasActiveInteraction = interacting,
				hasPendingAsyncWork = mainThreadTasks.isNotEmpty(),
			)
			if (timeoutSec > 0.0) {
				GLFW.glfwWaitEventsTimeout(timeoutSec)
			} else {
				GLFW.glfwPollEvents()
			}
			if (GLFW.glfwWindowShouldClose(glfwWindow)) break

			val nowNs = System.nanoTime()
			val dt = ((nowNs - lastTimeNs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.1f)
			lastTimeNs = nowNs

			if (anyInputActive()) {
				idlePacer.markActive(System.currentTimeMillis())
			}

			// Phase 2: DrainAsyncResults
			while (true) {
				val task = mainThreadTasks.poll() ?: break
				task()
			}

			// Phase 3: StepEvaluation(dt)
			onStepEvaluation(dt)

			// Phase 4: RenderViewportsToFBO
			onRenderFboViewports()

			// Phase 5: RenderImGuiFrame
			titleBarSupport.updateFrame()
			io.fontGlobalScale = 1.0f // Strictly enforced invariant

			imGuiGlfw.newFrame()
			imGuiGl3.newFrame()
			ImGui.newFrame()

			onRenderUi()

			imeBridge.syncFrame(glfwWindow)
			ImGui.render()

			GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, 0)
			GL33C.glViewport(0, 0, framebufferWidth, framebufferHeight)
			GL33C.glClearColor(clearR, clearG, clearB, 1.0f)
			GL33C.glClear(GL33C.GL_COLOR_BUFFER_BIT)
			imGuiGl3.renderDrawData(ImGui.getDrawData())

			// Phase 6: PresentAndPace
			if (io.hasConfigFlags(ImGuiConfigFlags.ViewportsEnable)) {
				val backupContext = GLFW.glfwGetCurrentContext()
				ImGui.updatePlatformWindows()
				ImGui.renderPlatformWindowsDefault()
				GLFW.glfwMakeContextCurrent(backupContext)
			}

			GLFW.glfwSwapBuffers(glfwWindow)
		}
	}

	private fun anyInputActive(): Boolean {
		val io = ImGui.getIO()
		return io.mouseDeltaX != 0f ||
			io.mouseDeltaY != 0f ||
			io.mouseWheel != 0f ||
			io.mouseWheelH != 0f ||
			ImGui.isAnyMouseDown() ||
			io.wantTextInput
	}

	/** Requests the host window to close on the next loop iteration. */
	fun requestClose() {
		if (glfwWindow != 0L) {
			GLFW.glfwSetWindowShouldClose(glfwWindow, true)
			GLFW.glfwPostEmptyEvent()
		}
	}

	override fun close() {
		if (!initialized) return
		initialized = false
		runCatching { fboRegistry.close() }
		runCatching { titleBarSupport.close() }
		runCatching { imGuiGl3.shutdown() }
		runCatching { imGuiGlfw.shutdown() }
		runCatching { ImGui.destroyContext() }
		runCatching { NativeFileDialogs.shutdown() }
		if (glfwWindow != 0L) {
			runCatching { Callbacks.glfwFreeCallbacks(glfwWindow) }
			runCatching { GLFW.glfwDestroyWindow(glfwWindow) }
			glfwWindow = 0L
		}
		dropCallback = null
		runCatching { GLFW.glfwTerminate() }
		runCatching { errorCallback?.free() }
		errorCallback = null
	}
}
