package io.github.psd2live.ui.imgui.platform

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference
import io.github.psd2live.ui.state.WindowMode
import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWNativeWin32
import kotlin.math.roundToInt

/** Axis-aligned integer screen rectangle in virtual desktop coordinates. */
data class ScreenRect(
	val x: Int,
	val y: Int,
	val width: Int,
	val height: Int,
) {
	val right: Int get() = x + width
	val bottom: Int get() = y + height
	val centerX: Int get() = x + width / 2
	val centerY: Int get() = y + height / 2

	fun contains(px: Int, py: Int): Boolean = px in x until right && py in y until bottom
}

/**
 * Pure window placement calculations for [WindowMode] (`WINDOWED`, `MAXIMIZED`, `FULLSCREEN`).
 * Mirrors the desktop behavior of `MainWindowModes.kt` without AWT/Swing dependencies.
 */
object WindowPlacementMath {

	/**
	 * Returns the maximized workarea for a monitor whose full bounds are [monitorBounds] and OS workarea
	 * is [workArea]. On Windows, if the OS workarea equals the full monitor (auto-hidden taskbar),
	 * subtracts 1px from height so an OpenGL surface does not block the taskbar from sliding in.
	 */
	fun maximizedBounds(
		monitorBounds: ScreenRect,
		workArea: ScreenRect,
		isWindows: Boolean = HostPlatform.current == HostPlatform.WINDOWS,
	): ScreenRect {
		return if (isWindows && workArea == monitorBounds && workArea.height > 1) {
			workArea.copy(height = workArea.height - 1)
		} else {
			workArea
		}
	}

	/**
	 * Computes windowed bounds of [preferredWidth] x [preferredHeight] clamped to [workArea].
	 * Keeps [preferredPos] when it fits completely within [workArea]; otherwise centers inside [workArea].
	 */
	fun fitWindowedBounds(
		preferredWidth: Int,
		preferredHeight: Int,
		preferredX: Int?,
		preferredY: Int?,
		workArea: ScreenRect,
	): ScreenRect {
		val w = preferredWidth.coerceIn(320.coerceAtMost(workArea.width.coerceAtLeast(1)), workArea.width.coerceAtLeast(1))
		val h = preferredHeight.coerceIn(240.coerceAtMost(workArea.height.coerceAtLeast(1)), workArea.height.coerceAtLeast(1))
		val fits = preferredX != null && preferredY != null &&
			preferredX >= workArea.x &&
			preferredY >= workArea.y &&
			preferredX + w <= workArea.right &&
			preferredY + h <= workArea.bottom
		return if (fits) {
			ScreenRect(preferredX!!, preferredY!!, w, h)
		} else {
			ScreenRect(
				x = workArea.x + (workArea.width - w) / 2,
				y = workArea.y + (workArea.height - h) / 2,
				width = w,
				height = h,
			)
		}
	}

	/**
	 * Computes restored windowed bounds when dragging from a maximized/fullscreen titlebar at
	 * [pointerScreenX], [pointerScreenY], keeping the cursor proportionally across the restored bar.
	 */
	fun restoreForDragBounds(
		currentBounds: ScreenRect,
		restoredWidth: Int,
		restoredHeight: Int,
		pointerScreenX: Int,
		pointerScreenY: Int,
	): ScreenRect {
		val w = restoredWidth.coerceAtLeast(320)
		val h = restoredHeight.coerceAtLeast(240)
		val across = if (currentBounds.width > 0) {
			((pointerScreenX - currentBounds.x).toFloat() / currentBounds.width.toFloat()).coerceIn(0.05f, 0.95f)
		} else {
			0.5f
		}
		val localY = (pointerScreenY - currentBounds.y).coerceIn(0, (h - 1).coerceAtLeast(0))
		return ScreenRect(
			x = pointerScreenX - (w * across).roundToInt(),
			y = pointerScreenY - localY,
			width = w,
			height = h,
		)
	}

	/** Picks the monitor containing the center of [windowBounds], falling back to the primary monitor. */
	fun selectMonitorIndex(windowBounds: ScreenRect, monitors: List<ScreenRect>): Int {
		if (monitors.isEmpty()) return -1
		val cx = windowBounds.centerX
		val cy = windowBounds.centerY
		val hit = monitors.indexOfFirst { it.contains(cx, cy) }
		return if (hit >= 0) hit else 0
	}
}

/**
 * Controls GLFW window placement across `WINDOWED`, `MAXIMIZED` (workarea), and `FULLSCREEN`
 * (monitor bounds + Windows `ITaskbarList2::MarkFullscreenWindow` so the custom titlebar stays visible).
 */
class WindowModeController(
	private val glfwWindow: Long,
	initialWidth: Int,
	initialHeight: Int,
) {
	var currentMode: WindowMode = WindowMode.WINDOWED
		private set

	var savedWindowedBounds: ScreenRect = ScreenRect(0, 0, initialWidth, initialHeight)
		private set

	init {
		captureWindowedBounds()
	}

	/** Captures current window bounds when in [WindowMode.WINDOWED]. */
	fun captureWindowedBounds() {
		if (currentMode != WindowMode.WINDOWED) return
		val x = IntArray(1)
		val y = IntArray(1)
		val w = IntArray(1)
		val h = IntArray(1)
		GLFW.glfwGetWindowPos(glfwWindow, x, y)
		GLFW.glfwGetWindowSize(glfwWindow, w, h)
		if (w[0] > 0 && h[0] > 0) {
			savedWindowedBounds = ScreenRect(x[0], y[0], w[0], h[0])
		}
	}

	/** Switches to [targetMode] on the monitor currently holding the window. */
	fun apply(targetMode: WindowMode) {
		if (currentMode == WindowMode.WINDOWED && targetMode != WindowMode.WINDOWED) {
			captureWindowedBounds()
		}
		val prevMode = currentMode
		currentMode = targetMode

		val monitor = activeMonitorHandle()
		if (monitor == 0L) return
		val monBounds = monitorBounds(monitor)
		val workArea = monitorWorkArea(monitor)

		if (prevMode == WindowMode.FULLSCREEN && targetMode != WindowMode.FULLSCREEN) {
			Win32TaskbarFullscreen.markGlfwWindow(glfwWindow, fullscreen = false)
		}

		// Keep the OS window out of native GLFW fullscreen mode so our frameless titlebar remains interactive,
		// and clear GLFW_ICONIFIED / GLFW_MAXIMIZED before applying explicit workarea or monitor bounds.
		if (GLFW.glfwGetWindowAttrib(glfwWindow, GLFW.GLFW_MAXIMIZED) == GLFW.GLFW_TRUE && targetMode != WindowMode.MAXIMIZED) {
			GLFW.glfwRestoreWindow(glfwWindow)
		}

		val target = when (targetMode) {
			WindowMode.WINDOWED -> WindowPlacementMath.fitWindowedBounds(
				preferredWidth = savedWindowedBounds.width,
				preferredHeight = savedWindowedBounds.height,
				preferredX = savedWindowedBounds.x,
				preferredY = savedWindowedBounds.y,
				workArea = workArea,
			)
			WindowMode.MAXIMIZED -> WindowPlacementMath.maximizedBounds(monBounds, workArea)
			WindowMode.FULLSCREEN -> monBounds
		}

		GLFW.glfwSetWindowPos(glfwWindow, target.x, target.y)
		GLFW.glfwSetWindowSize(glfwWindow, target.width, target.height)

		if (targetMode == WindowMode.FULLSCREEN) {
			Win32TaskbarFullscreen.markGlfwWindow(glfwWindow, fullscreen = true)
		}
	}

	/** Toggles between [WindowMode.WINDOWED] and [WindowMode.MAXIMIZED]. */
	fun toggleMaximize() {
		apply(if (currentMode == WindowMode.MAXIMIZED) WindowMode.WINDOWED else WindowMode.MAXIMIZED)
	}

	/** Toggles [WindowMode.FULLSCREEN] (restoring to [WindowMode.WINDOWED] when already fullscreen). */
	fun toggleFullscreen() {
		apply(if (currentMode == WindowMode.FULLSCREEN) WindowMode.WINDOWED else WindowMode.FULLSCREEN)
	}

	/** Restores from maximized/fullscreen during a titlebar drag at [pointerScreenX], [pointerScreenY]. */
	fun restoreForDrag(pointerScreenX: Int, pointerScreenY: Int) {
		if (currentMode == WindowMode.WINDOWED) return
		val x = IntArray(1)
		val y = IntArray(1)
		val w = IntArray(1)
		val h = IntArray(1)
		GLFW.glfwGetWindowPos(glfwWindow, x, y)
		GLFW.glfwGetWindowSize(glfwWindow, w, h)
		val current = ScreenRect(x[0], y[0], w[0], h[0])
		val target = WindowPlacementMath.restoreForDragBounds(
			currentBounds = current,
			restoredWidth = savedWindowedBounds.width,
			restoredHeight = savedWindowedBounds.height,
			pointerScreenX = pointerScreenX,
			pointerScreenY = pointerScreenY,
		)
		if (currentMode == WindowMode.FULLSCREEN) {
			Win32TaskbarFullscreen.markGlfwWindow(glfwWindow, fullscreen = false)
		}
		currentMode = WindowMode.WINDOWED
		savedWindowedBounds = target
		GLFW.glfwSetWindowPos(glfwWindow, target.x, target.y)
		GLFW.glfwSetWindowSize(glfwWindow, target.width, target.height)
	}

	/** Returns the current monitor handle containing the window center, or primary monitor. */
	fun activeMonitorHandle(): Long {
		val wx = IntArray(1)
		val wy = IntArray(1)
		val ww = IntArray(1)
		val wh = IntArray(1)
		GLFW.glfwGetWindowPos(glfwWindow, wx, wy)
		GLFW.glfwGetWindowSize(glfwWindow, ww, wh)
		val winRect = ScreenRect(wx[0], wy[0], ww[0].coerceAtLeast(1), wh[0].coerceAtLeast(1))

		val monitorsBuf = GLFW.glfwGetMonitors()
		if (monitorsBuf != null && monitorsBuf.limit() > 0) {
			val handles = LongArray(monitorsBuf.limit()) { i -> monitorsBuf.get(i) }
			val rects = handles.map(::monitorBounds)
			val idx = WindowPlacementMath.selectMonitorIndex(winRect, rects)
			if (idx >= 0) return handles[idx]
		}
		return GLFW.glfwGetPrimaryMonitor()
	}

	companion object {
		fun monitorBounds(monitor: Long): ScreenRect {
			val mx = IntArray(1)
			val my = IntArray(1)
			GLFW.glfwGetMonitorPos(monitor, mx, my)
			val vid = GLFW.glfwGetVideoMode(monitor)
			val mw = vid?.width() ?: 1920
			val mh = vid?.height() ?: 1080
			return ScreenRect(mx[0], my[0], mw, mh)
		}

		fun monitorWorkArea(monitor: Long): ScreenRect {
			val wx = IntArray(1)
			val wy = IntArray(1)
			val ww = IntArray(1)
			val wh = IntArray(1)
			GLFW.glfwGetMonitorWorkarea(monitor, wx, wy, ww, wh)
			return if (ww[0] > 0 && wh[0] > 0) ScreenRect(wx[0], wy[0], ww[0], wh[0]) else monitorBounds(monitor)
		}
	}
}

/**
 * Marks a Windows HWND as fullscreen via `ITaskbarList2::MarkFullscreenWindow` so the Windows
 * taskbar drops behind our frameless fullscreen window while keeping the custom titlebar active.
 */
object Win32TaskbarFullscreen {
	@Structure.FieldOrder("data1", "data2", "data3", "data4")
	class Guid(
		data1: Int = 0,
		data2: Short = 0,
		data3: Short = 0,
		data4: ByteArray = ByteArray(8),
	) : Structure() {
		@JvmField var data1 = data1
		@JvmField var data2 = data2
		@JvmField var data3 = data3
		@JvmField var data4 = data4
	}

	@Suppress("FunctionName")
	private interface Ole32 : Library {
		fun CoInitializeEx(reserved: Pointer?, coInit: Int): Int
		fun CoCreateInstance(clsid: Guid, outer: Pointer?, context: Int, iid: Guid, result: PointerByReference): Int
	}

	private fun guid(d1: Int, d2: Int, d3: Int, vararg d4: Int) =
		Guid(d1, d2.toShort(), d3.toShort(), ByteArray(8) { d4[it].toByte() })

	private val taskbarClass = guid(0x56FDF344, 0xFD6D, 0x11D0, 0x95, 0x8A, 0x00, 0x60, 0x97, 0xC9, 0xA0, 0x90)
	private val taskbarList2 = guid(0x602D4995, 0xB13A, 0x429B, 0xA6, 0x6E, 0x19, 0x35, 0xE4, 0x4F, 0x43, 0x17)

	private const val HR_INIT = 3
	private const val MARK_FULLSCREEN_WINDOW = 8

	private val taskbar: Pointer? by lazy {
		if (HostPlatform.current != HostPlatform.WINDOWS) return@lazy null
		runCatching {
			val ole32 = Native.load("ole32", Ole32::class.java)
			ole32.CoInitializeEx(null, 2) // COINIT_APARTMENTTHREADED
			val result = PointerByReference()
			if (ole32.CoCreateInstance(taskbarClass, null, 1 /* CLSCTX_INPROC_SERVER */, taskbarList2, result) != 0) {
				return@runCatching null
			}
			result.value.also { if (call(it, HR_INIT) != 0) return@runCatching null }
		}.getOrNull()
	}

	private fun call(target: Pointer, index: Int, vararg arguments: Any): Int {
		val method = target.getPointer(0).getPointer(index.toLong() * Native.POINTER_SIZE)
		return Function.getFunction(method).invokeInt(arrayOf(target, *arguments))
	}

	fun markGlfwWindow(glfwWindow: Long, fullscreen: Boolean) {
		if (HostPlatform.current != HostPlatform.WINDOWS || glfwWindow == 0L) return
		val hwndValue = runCatching { GLFWNativeWin32.glfwGetWin32Window(glfwWindow) }.getOrDefault(0L)
		if (hwndValue == 0L) return
		val list = taskbar ?: return
		runCatching {
			call(list, MARK_FULLSCREEN_WINDOW, Pointer.createConstant(hwndValue), if (fullscreen) 1 else 0)
		}
	}
}
