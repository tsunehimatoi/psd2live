/**
 * Native LWJGL3/GLFW desktop window host running Compose's headless CanvasLayersComposeScene
 * on a shared OpenGL 3.3+ DirectContext without AWT, Swing EDT, or SkiaLayer.
 */
package io.github.psd2live.ui.host

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.SingleComposeSceneRenderingScope
import androidx.compose.ui.scene.hasInvalidations
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import io.github.psd2live.agent.AgentMcpController
import io.github.psd2live.render.ExternalWindowHost
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.util.UiThreadDispatch
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.PSD2LiveHeadlessApp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.FramebufferFormat
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skiko.SkikoRenderDelegate
import org.lwjgl.glfw.Callbacks
import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWDropCallback
import org.lwjgl.glfw.GLFWErrorCallback
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * Native LWJGL3 / GLFW desktop window host running Compose's headless [CanvasLayersComposeScene] directly on a
 * shared OpenGL 3.3+ `DirectContext` with zero AWT, Swing EDT, `SkiaLayer`, or `SkikoInternals` reflection.
 *
 * All GPU canvases, `p2l_gpu` OpenGL previews, [io.github.psd2live.render.GpuThumbnailService], and
 * [io.github.psd2live.render.SkiaShelfAtlas] share the exact same GLFW OpenGL context on the GLFW main thread.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
object GlfwComposeHost {

	/** Coroutine dispatcher executing Compose effects & UI tasks directly on the GLFW render loop thread. */
	class MainThreadDispatcher(
		private val ownerThread: Thread,
		private val wakeup: () -> Unit,
	) : CoroutineDispatcher(), UiThreadDispatch.Host {
		private val queue = ConcurrentLinkedQueue<Runnable>()

		override fun isUiThread(): Boolean = Thread.currentThread() === ownerThread

		override fun post(action: () -> Unit) {
			queue.offer(Runnable(action))
			wakeup()
		}

		override fun dispatch(context: CoroutineContext, block: Runnable) {
			queue.offer(block)
			wakeup()
		}

		fun drainAll(maxTasks: Int = 256): Int {
			var ran = 0
			while (ran < maxTasks) {
				val task = queue.poll() ?: break
				try {
					task.run()
				} catch (t: Throwable) {
					if (t is VirtualMachineError) throw t
					System.err.println("GLFW UI task failed: $t")
					t.printStackTrace()
				}
				ran++
			}
			return ran
		}
	}

	/** Live GLFW host session usable both by `Main.kt --glfw` and automated benchmark harnesses. */
	class Session internal constructor(
		val windowHandle: Long,
		val windowGpu: WindowGpu,
		val scene: ComposeScene,
		private val frameRecomposer: FrameRecomposer,
		val dispatcher: MainThreadDispatcher,
		private val directContext: DirectContext,
		private val openFlag: AtomicBoolean,
		private val focusedFlag: AtomicBoolean,
		private val redrawFlag: AtomicBoolean,
		private val getScale: () -> Float,
		private val getRefreshHz: () -> Int,
		private val renderDelegate: SkikoRenderDelegate,
	) : AutoCloseable {
		private var backendTarget: BackendRenderTarget? = null
		private var surface: Surface? = null
		private var fbWidth: Int = 0
		private var fbHeight: Int = 0
		private var cursorX: Float = 0f
		private var cursorY: Float = 0f
		private var pressedButtonsMask: Int = 0
		private var modFlags: Int = 0
		private var pendingMovePos: Offset? = null
		private var pendingScrollDelta: Offset = Offset.Zero
		private var pendingScrollPos: Offset = Offset.Zero
		private var closed = false

		val framebufferWidth: Int get() = fbWidth
		val framebufferHeight: Int get() = fbHeight
		val contentScale: Float get() = getScale()

		internal fun recordPointerMove(xPx: Float, yPx: Float) {
			cursorX = xPx
			cursorY = yPx
			pendingMovePos = Offset(xPx, yPx)
			redrawFlag.set(true)
		}

		internal fun recordPointerButton(button: Int, pressed: Boolean, mods: Int) {
			modFlags = mods
			val bit = when (button) {
				GLFW.GLFW_MOUSE_BUTTON_LEFT -> 1
				GLFW.GLFW_MOUSE_BUTTON_RIGHT -> 2
				GLFW.GLFW_MOUSE_BUTTON_MIDDLE -> 4
				else -> 0
			}
			if (pressed) pressedButtonsMask = pressedButtonsMask or bit
			else pressedButtonsMask = pressedButtonsMask and bit.inv()
			val pointerBtn = when (button) {
				GLFW.GLFW_MOUSE_BUTTON_LEFT -> PointerButton.Primary
				GLFW.GLFW_MOUSE_BUTTON_RIGHT -> PointerButton.Secondary
				GLFW.GLFW_MOUSE_BUTTON_MIDDLE -> PointerButton.Tertiary
				else -> null
			}
			flushPendingMove()
			scene.sendPointerEvent(
				eventType = if (pressed) PointerEventType.Press else PointerEventType.Release,
				position = Offset(cursorX, cursorY),
				type = PointerType.Mouse,
				buttons = toPointerButtons(pressedButtonsMask),
				keyboardModifiers = toKeyboardModifiers(modFlags),
				button = pointerBtn,
			)
			redrawFlag.set(true)
		}

		internal fun recordScroll(xOffset: Double, yOffset: Double) {
			// GLFW reports +y for scroll-up; Compose Desktop expects +y for scroll-down.
			pendingScrollPos = Offset(cursorX, cursorY)
			pendingScrollDelta = Offset(
				pendingScrollDelta.x - xOffset.toFloat(),
				pendingScrollDelta.y - yOffset.toFloat(),
			)
			redrawFlag.set(true)
		}

		internal fun recordKey(glfwKey: Int, action: Int, mods: Int) {
			modFlags = mods
			val type = when (action) {
				GLFW.GLFW_PRESS, GLFW.GLFW_REPEAT -> KeyEventType.KeyDown
				GLFW.GLFW_RELEASE -> KeyEventType.KeyUp
				else -> return
			}
			val key = mapGlfwKey(glfwKey) ?: return
			scene.sendKeyEvent(
				KeyEvent(
					key = key,
					type = type,
					isCtrlPressed = (mods and GLFW.GLFW_MOD_CONTROL) != 0,
					isShiftPressed = (mods and GLFW.GLFW_MOD_SHIFT) != 0,
					isAltPressed = (mods and GLFW.GLFW_MOD_ALT) != 0,
					isMetaPressed = (mods and GLFW.GLFW_MOD_SUPER) != 0,
				),
			)
			redrawFlag.set(true)
		}

		internal fun recordChar(codePoint: Int) {
			scene.sendKeyEvent(
				KeyEvent(
					key = Key.Unknown,
					type = KeyEventType.KeyDown,
					codePoint = codePoint,
					isCtrlPressed = (modFlags and GLFW.GLFW_MOD_CONTROL) != 0,
					isShiftPressed = (modFlags and GLFW.GLFW_MOD_SHIFT) != 0,
					isAltPressed = (modFlags and GLFW.GLFW_MOD_ALT) != 0,
					isMetaPressed = (modFlags and GLFW.GLFW_MOD_SUPER) != 0,
				),
			)
			redrawFlag.set(true)
		}

		/** Synthetic pointer/wheel helpers for automated benchmarks running on the GLFW thread. */
		fun injectMove(xPx: Float, yPx: Float) = recordPointerMove(xPx, yPx)

		fun injectWheel(xPx: Float, yPx: Float, deltaY: Double) {
			cursorX = xPx
			cursorY = yPx
			recordScroll(0.0, deltaY)
		}

		fun shouldClose(): Boolean = closed || !openFlag.get() || GLFW.glfwWindowShouldClose(windowHandle)

		fun requestClose() {
			if (!closed) GLFW.glfwSetWindowShouldClose(windowHandle, true)
		}

		/** Runs one full GLFW poll + UI-task drain + Compose/GPU render + swapBuffers frame. Returns frame duration in ns. */
		fun stepFrame(pollEvents: Boolean = true, swapBuffers: Boolean = true): Long {
			if (closed) return 0L
			val frameStart = System.nanoTime()
			if (pollEvents) GLFW.glfwPollEvents()
			dispatcher.drainAll()
			flushPendingInputs()
			Snapshot.sendApplyNotifications()
			ensureSurface()
			val surf = surface ?: return 0L
			val scale = getScale()
			if (scene.density.density != scale) {
				scene.density = Density(scale, 1f)
			}
			val wantedSize = IntSize(fbWidth, fbHeight)
			if (scene.size != wantedSize) {
				scene.size = wantedSize
			}
			redrawFlag.set(false)
			val nanoTime = System.nanoTime()
			windowGpu.renderExternalFrame(
				canvas = surf.canvas,
				width = fbWidth,
				height = fbHeight,
				nanoTime = nanoTime,
				renderDelegate = renderDelegate,
			)
			directContext.flush()
			if (swapBuffers) GLFW.glfwSwapBuffers(windowHandle)
			return System.nanoTime() - frameStart
		}

		private fun flushPendingMove() {
			val pos = pendingMovePos ?: return
			pendingMovePos = null
			scene.sendPointerEvent(
				eventType = PointerEventType.Move,
				position = pos,
				type = PointerType.Mouse,
				buttons = toPointerButtons(pressedButtonsMask),
				keyboardModifiers = toKeyboardModifiers(modFlags),
			)
		}

		private fun flushPendingInputs() {
			flushPendingMove()
			if (pendingScrollDelta != Offset.Zero) {
				val delta = pendingScrollDelta
				val pos = pendingScrollPos
				pendingScrollDelta = Offset.Zero
				scene.sendPointerEvent(
					eventType = PointerEventType.Scroll,
					position = pos,
					scrollDelta = delta,
					type = PointerType.Mouse,
					buttons = toPointerButtons(pressedButtonsMask),
					keyboardModifiers = toKeyboardModifiers(modFlags),
				)
			}
		}

		private fun ensureSurface() {
			MemoryStack.stackPush().use { stack ->
				val wBuf = stack.mallocInt(1)
				val hBuf = stack.mallocInt(1)
				GLFW.glfwGetFramebufferSize(windowHandle, wBuf, hBuf)
				val w = wBuf.get(0).coerceAtLeast(1)
				val h = hBuf.get(0).coerceAtLeast(1)
				if (surface != null && w == fbWidth && h == fbHeight) return
				runQuietly { surface?.close() }
				runQuietly { backendTarget?.close() }
				surface = null
				backendTarget = null
				fbWidth = w
				fbHeight = h
				GL11.glViewport(0, 0, w, h)
				val target = BackendRenderTarget.makeGL(
					width = w,
					height = h,
					sampleCnt = 0,
					stencilBits = 8,
					fbId = 0,
					fbFormat = FramebufferFormat.GR_GL_RGBA8,
				)
				val created = Surface.makeFromBackendRenderTarget(
					context = directContext,
					rt = target,
					origin = SurfaceOrigin.BOTTOM_LEFT,
					colorFormat = SurfaceColorFormat.RGBA_8888,
					colorSpace = ColorSpace.sRGB,
				)
				backendTarget = target
				surface = created
			}
		}

		override fun close() {
			if (closed) return
			closed = true
			try {
				runQuietly { GLFW.glfwMakeContextCurrent(windowHandle) }
				runQuietly { scene.close() }
				runQuietly { frameRecomposer.close() }
				SkiaGpu.unregisterExternalPrimary(windowGpu)
			} finally {
				openFlag.set(false)
			}
			runQuietly { surface?.close() }
			runQuietly { backendTarget?.close() }
			surface = null
			backendTarget = null
			runQuietly { directContext.close() }
			if (UiThreadDispatch.active() === dispatcher) {
				UiThreadDispatch.install(null)
			}
			runQuietly { Callbacks.glfwFreeCallbacks(windowHandle) }
			runQuietly { GLFW.glfwDestroyWindow(windowHandle) }
			runQuietly { GLFW.glfwSetErrorCallback(null)?.free() }
			runBestEffort("GlfwComposeHost.terminate") { GLFW.glfwTerminate() }
		}

		internal fun waitForNextEventOrFrame(timeoutSeconds: Double = 0.016) {
			if (!redrawFlag.get() && !scene.hasInvalidations() && !frameRecomposer.hasPendingWork()) {
				GLFW.glfwWaitEventsTimeout(timeoutSeconds)
			}
		}
	}

	internal fun resolveOpenGlProfileHint(isMac: Boolean = io.github.psd2live.render.GraphicsSettings.isMac): Pair<Int, Boolean> =
		if (isMac) GLFW.GLFW_OPENGL_CORE_PROFILE to true else GLFW.GLFW_OPENGL_COMPAT_PROFILE to false

	internal fun cursorToFramebufferPx(
		xpos: Double,
		ypos: Double,
		windowWidth: Int,
		windowHeight: Int,
		framebufferWidth: Int,
		framebufferHeight: Int,
	): Pair<Float, Float> {
		val sx = framebufferWidth.coerceAtLeast(1).toDouble() / windowWidth.coerceAtLeast(1).toDouble()
		val sy = framebufferHeight.coerceAtLeast(1).toDouble() / windowHeight.coerceAtLeast(1).toDouble()
		return (xpos * sx).toFloat() to (ypos * sy).toFloat()
	}

	/**
	 * Creates and opens a live GLFW OpenGL 3.3+ window bound to a headless [CanvasLayersComposeScene] and [WindowGpu].
	 * Must be called on the thread that will pump [Session.stepFrame] (on macOS, the main thread).
	 */
	fun openSession(
		width: Int = 1400,
		height: Int = 900,
		title: String = "PSD2Live (GLFW)",
		vsync: Boolean = true,
		visible: Boolean = true,
		onFileDrop: ((List<File>) -> Unit)? = null,
		content: @Composable () -> Unit,
	): Session {
		androidx.compose.ui.platform.registerSkikoComposeImplementation()
		GLFWErrorCallback.createPrint(System.err).set()
		check(GLFW.glfwInit()) { "Failed to initialize GLFW" }
		val (glProfile, forwardCompat) = resolveOpenGlProfileHint()
		GLFW.glfwDefaultWindowHints()
		GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, if (visible) GLFW.GLFW_TRUE else GLFW.GLFW_FALSE)
		GLFW.glfwWindowHint(GLFW.GLFW_RESIZABLE, GLFW.GLFW_TRUE)
		GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 3)
		GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 3)
		GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, glProfile)
		if (forwardCompat) {
			GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_FORWARD_COMPAT, GLFW.GLFW_TRUE)
		}
		GLFW.glfwWindowHint(GLFW.GLFW_DOUBLEBUFFER, GLFW.GLFW_TRUE)
		GLFW.glfwWindowHint(GLFW.GLFW_STENCIL_BITS, 8)
		GLFW.glfwWindowHint(GLFW.GLFW_SCALE_TO_MONITOR, GLFW.GLFW_TRUE)

		val handle = GLFW.glfwCreateWindow(width, height, title, MemoryUtil.NULL, MemoryUtil.NULL)
		check(handle != MemoryUtil.NULL) { "Failed to create GLFW window" }
		GLFW.glfwMakeContextCurrent(handle)
		GL.createCapabilities()
		GLFW.glfwSwapInterval(if (vsync) 1 else 0)

		val ownerThread = Thread.currentThread()
		val openFlag = AtomicBoolean(true)
		val focusedFlag = AtomicBoolean(true)
		val redrawFlag = AtomicBoolean(true)
		val directContext = DirectContext.makeGL()

		var cachedScale = queryContentScale(handle)
		var cachedRefreshHz = queryRefreshRateHz(handle)

		val dispatcher = MainThreadDispatcher(ownerThread) {
			redrawFlag.set(true)
			GLFW.glfwPostEmptyEvent()
		}
		UiThreadDispatch.install(dispatcher)

		val hostBridge = createExternalHost(
			openFlag = openFlag,
			focusedFlag = focusedFlag,
			redrawFlag = redrawFlag,
			getScale = { cachedScale },
			getRefreshHz = { cachedRefreshHz },
			getDirectContext = { directContext.takeIf { !it.isClosed } },
			postEmptyEvent = { GLFW.glfwPostEmptyEvent() },
		)

		val windowGpu = WindowGpu.createForGlfw(handle, ownerThread, hostBridge)
		SkiaGpu.registerExternalPrimary(windowGpu)

		var initialW = width
		var initialH = height
		MemoryStack.stackPush().use { stack ->
			val wBuf = stack.mallocInt(1)
			val hBuf = stack.mallocInt(1)
			GLFW.glfwGetFramebufferSize(handle, wBuf, hBuf)
			initialW = wBuf.get(0).coerceAtLeast(1)
			initialH = hBuf.get(0).coerceAtLeast(1)
		}

		val invalidateScene: () -> Unit = {
			redrawFlag.set(true)
			windowGpu.markExternalSceneInvalidated()
			GLFW.glfwPostEmptyEvent()
		}
		val frameRecomposer = FrameRecomposer(
			coroutineContext = dispatcher,
			invalidate = invalidateScene,
		)
		val renderingScope = SingleComposeSceneRenderingScope(scheduleFrame = invalidateScene)
		val scene = CanvasLayersComposeScene(
			frameRecomposer = frameRecomposer,
			density = Density(cachedScale, 1f),
			layoutDirection = LayoutDirection.Ltr,
			size = IntSize(initialW, initialH),
			invalidateLayout = renderingScope::onSceneInvalidation,
			invalidateDraw = renderingScope::onSceneInvalidation,
		)
		val renderDelegate = object : SkikoRenderDelegate {
			override fun onRender(canvas: SkiaCanvas, width: Int, height: Int, nanoTime: Long) {
				with(renderingScope) {
					scene.render(frameRecomposer, canvas.asComposeCanvas(), nanoTime)
				}
			}
		}
		windowGpu.installExternalCompositor(
			renderDelegate = renderDelegate,
			hasInvalidations = { scene.hasInvalidations() || frameRecomposer.hasPendingWork() },
			sceneObject = scene,
		)

		val session = Session(
			windowHandle = handle,
			windowGpu = windowGpu,
			scene = scene,
			frameRecomposer = frameRecomposer,
			dispatcher = dispatcher,
			directContext = directContext,
			openFlag = openFlag,
			focusedFlag = focusedFlag,
			redrawFlag = redrawFlag,
			getScale = { cachedScale },
			getRefreshHz = { cachedRefreshHz },
			renderDelegate = renderDelegate,
		)

		GLFW.glfwSetWindowContentScaleCallback(handle) { _, xScale, _ ->
			cachedScale = xScale.coerceAtLeast(0.5f)
			redrawFlag.set(true)
		}
		GLFW.glfwSetWindowFocusCallback(handle) { _, focused ->
			focusedFlag.set(focused)
			redrawFlag.set(true)
		}
		GLFW.glfwSetFramebufferSizeCallback(handle) { _, _, _ ->
			cachedRefreshHz = queryRefreshRateHz(handle)
			redrawFlag.set(true)
		}
		GLFW.glfwSetCursorPosCallback(handle) { _, xpos, ypos ->
			// Derive exact window->framebuffer ratio dynamically: on Windows/X11 with GLFW_SCALE_TO_MONITOR
			// window size == framebuffer size (1:1), while on macOS/Wayland framebuffer size == window size * scale.
			val (px, py) = MemoryStack.stackPush().use { stack ->
				val ww = stack.mallocInt(1)
				val wh = stack.mallocInt(1)
				val fw = stack.mallocInt(1)
				val fh = stack.mallocInt(1)
				GLFW.glfwGetWindowSize(handle, ww, wh)
				GLFW.glfwGetFramebufferSize(handle, fw, fh)
				cursorToFramebufferPx(xpos, ypos, ww.get(0), wh.get(0), fw.get(0), fh.get(0))
			}
			session.recordPointerMove(px, py)
		}
		GLFW.glfwSetMouseButtonCallback(handle) { _, button, action, mods ->
			session.recordPointerButton(button, action == GLFW.GLFW_PRESS, mods)
		}
		GLFW.glfwSetScrollCallback(handle) { _, xoffset, yoffset ->
			session.recordScroll(xoffset, yoffset)
		}
		GLFW.glfwSetKeyCallback(handle) { _, key, _, action, mods ->
			session.recordKey(key, action, mods)
		}
		GLFW.glfwSetCharCallback(handle) { _, codepoint ->
			session.recordChar(codepoint)
		}
		if (onFileDrop != null) {
			GLFW.glfwSetDropCallback(handle) { _, count, names ->
				val files = ArrayList<File>(count)
				for (i in 0 until count) {
					val path = GLFWDropCallback.getName(names, i)
					if (path.isNotBlank()) files.add(File(path))
				}
				if (files.isNotEmpty()) onFileDrop(files)
			}
		}

		scene.setContent(frameRecomposer.compositionContext, content)
		// Run an initial turn so WindowGpu initializes OpenGL capabilities + p2l_gpu immediately.
		session.stepFrame(pollEvents = true, swapBuffers = true)
		return session
	}

	/** Launches the full PSD2Live desktop editor inside a native GLFW window until closed. */
	fun runEditor(
		viewModel: PSD2LiveViewModel,
		agentMcp: AgentMcpController? = null,
		width: Int = 1400,
		height: Int = 900,
		title: String = "PSD2Live",
		vsync: Boolean = true,
	) {
		val dropScope = CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
		val session = openSession(
			width = width,
			height = height,
			title = title,
			vsync = vsync,
			visible = true,
			onFileDrop = { files ->
				dropScope.launch {
					for (file in files) {
						viewModel.openExternalFile(file.absolutePath)
					}
				}
			},
		) {
			PSD2LiveHeadlessApp(
				viewModel = viewModel,
				agentMcp = agentMcp,
				onCloseRequest = {
					viewModel.close()
				},
			)
		}
		try {
			while (!session.shouldClose()) {
				session.waitForNextEventOrFrame(if (vsync) 0.016 else 0.008)
				session.stepFrame(pollEvents = true, swapBuffers = true)
			}
		} finally {
			runQuietly { viewModel.close() }
			session.close()
		}
	}

	internal fun createExternalHost(
		openFlag: AtomicBoolean,
		focusedFlag: AtomicBoolean,
		redrawFlag: AtomicBoolean,
		getScale: () -> Float,
		getRefreshHz: () -> Int,
		getDirectContext: () -> DirectContext?,
		postEmptyEvent: () -> Unit,
	): ExternalWindowHost = object : ExternalWindowHost {
		// Remains true while the GLFW window and GL context are still alive, including after glfwWindowShouldClose
		// triggers loop exit, until Session.close() finishes unregisterExternalPrimary and clears openFlag.
		override fun isOpen(): Boolean = openFlag.get()
		override fun isFocused(): Boolean = focusedFlag.get()
		override fun contentScale(): Float = getScale()
		override fun refreshRateHz(): Int = getRefreshHz()
		override fun directContext(): DirectContext? = getDirectContext()
		override fun requestRedraw() {
			redrawFlag.set(true)
			postEmptyEvent()
		}
	}

	private fun queryContentScale(window: Long): Float = MemoryStack.stackPush().use { stack ->
		val sx = stack.mallocFloat(1)
		val sy = stack.mallocFloat(1)
		GLFW.glfwGetWindowContentScale(window, sx, sy)
		sx.get(0).takeIf { it.isFinite() && it >= 0.5f } ?: 1f
	}

	private fun queryRefreshRateHz(window: Long): Int {
		val monitor = GLFW.glfwGetWindowMonitor(window).takeIf { it != MemoryUtil.NULL }
			?: GLFW.glfwGetPrimaryMonitor()
		if (monitor == MemoryUtil.NULL) return 60
		return GLFW.glfwGetVideoMode(monitor)?.refreshRate()?.takeIf { it > 0 } ?: 60
	}

	private fun toPointerButtons(mask: Int): PointerButtons = PointerButtons(
		isPrimaryPressed = (mask and 1) != 0,
		isSecondaryPressed = (mask and 2) != 0,
		isTertiaryPressed = (mask and 4) != 0,
	)

	private fun toKeyboardModifiers(mods: Int): PointerKeyboardModifiers = PointerKeyboardModifiers(
		isCtrlPressed = (mods and GLFW.GLFW_MOD_CONTROL) != 0,
		isShiftPressed = (mods and GLFW.GLFW_MOD_SHIFT) != 0,
		isAltPressed = (mods and GLFW.GLFW_MOD_ALT) != 0,
		isMetaPressed = (mods and GLFW.GLFW_MOD_SUPER) != 0,
	)

	private fun mapGlfwKey(glfwKey: Int): Key? = when (glfwKey) {
		GLFW.GLFW_KEY_ESCAPE -> Key.Escape
		GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER -> Key.Enter
		GLFW.GLFW_KEY_TAB -> Key.Tab
		GLFW.GLFW_KEY_BACKSPACE -> Key.Backspace
		GLFW.GLFW_KEY_DELETE -> Key.Delete
		GLFW.GLFW_KEY_SPACE -> Key.Spacebar
		GLFW.GLFW_KEY_LEFT -> Key.DirectionLeft
		GLFW.GLFW_KEY_RIGHT -> Key.DirectionRight
		GLFW.GLFW_KEY_UP -> Key.DirectionUp
		GLFW.GLFW_KEY_DOWN -> Key.DirectionDown
		GLFW.GLFW_KEY_HOME -> Key.MoveHome
		GLFW.GLFW_KEY_END -> Key.MoveEnd
		GLFW.GLFW_KEY_PAGE_UP -> Key.PageUp
		GLFW.GLFW_KEY_PAGE_DOWN -> Key.PageDown
		GLFW.GLFW_KEY_A -> Key.A
		GLFW.GLFW_KEY_B -> Key.B
		GLFW.GLFW_KEY_C -> Key.C
		GLFW.GLFW_KEY_D -> Key.D
		GLFW.GLFW_KEY_E -> Key.E
		GLFW.GLFW_KEY_F -> Key.F
		GLFW.GLFW_KEY_G -> Key.G
		GLFW.GLFW_KEY_H -> Key.H
		GLFW.GLFW_KEY_I -> Key.I
		GLFW.GLFW_KEY_J -> Key.J
		GLFW.GLFW_KEY_K -> Key.K
		GLFW.GLFW_KEY_L -> Key.L
		GLFW.GLFW_KEY_M -> Key.M
		GLFW.GLFW_KEY_N -> Key.N
		GLFW.GLFW_KEY_O -> Key.O
		GLFW.GLFW_KEY_P -> Key.P
		GLFW.GLFW_KEY_Q -> Key.Q
		GLFW.GLFW_KEY_R -> Key.R
		GLFW.GLFW_KEY_S -> Key.S
		GLFW.GLFW_KEY_T -> Key.T
		GLFW.GLFW_KEY_U -> Key.U
		GLFW.GLFW_KEY_V -> Key.V
		GLFW.GLFW_KEY_W -> Key.W
		GLFW.GLFW_KEY_X -> Key.X
		GLFW.GLFW_KEY_Y -> Key.Y
		GLFW.GLFW_KEY_Z -> Key.Z
		GLFW.GLFW_KEY_0 -> Key.Zero
		GLFW.GLFW_KEY_1 -> Key.One
		GLFW.GLFW_KEY_2 -> Key.Two
		GLFW.GLFW_KEY_3 -> Key.Three
		GLFW.GLFW_KEY_4 -> Key.Four
		GLFW.GLFW_KEY_5 -> Key.Five
		GLFW.GLFW_KEY_6 -> Key.Six
		GLFW.GLFW_KEY_7 -> Key.Seven
		GLFW.GLFW_KEY_8 -> Key.Eight
		GLFW.GLFW_KEY_9 -> Key.Nine
		else -> null
	}
}
