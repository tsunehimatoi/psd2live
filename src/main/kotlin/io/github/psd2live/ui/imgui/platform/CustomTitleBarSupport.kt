package io.github.psd2live.ui.imgui.platform

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import io.github.psd2live.ui.state.WindowMode
import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWNativeCocoa
import org.lwjgl.glfw.GLFWNativeWin32
import java.util.concurrent.CopyOnWriteArrayList

/** Screen-space hit-test rectangle for interactive controls inside the custom frameless titlebar. */
data class TitleBarInteractiveRect(
	val minX: Float,
	val minY: Float,
	val maxX: Float,
	val maxY: Float,
	val isMaximizeButton: Boolean = false,
) {
	fun contains(x: Float, y: Float): Boolean = x in minX..maxX && y in minY..maxY
}

/** Platform-neutral hit-test classification for a frameless window. */
enum class TitleBarHitZone(val win32Code: Int) {
	CLIENT(1),
	CAPTION(2),
	MAX_BUTTON(9),
	LEFT(10),
	RIGHT(11),
	TOP(12),
	TOP_LEFT(13),
	TOP_RIGHT(14),
	BOTTOM(15),
	BOTTOM_LEFT(16),
	BOTTOM_RIGHT(17),
}

/**
 * Pure hit-test geometry shared by Windows `WM_NCHITTEST` and Linux CSD resize/drag handlers.
 * Interactive titlebar widgets registered in [InteractiveRectRegistry] return [TitleBarHitZone.CLIENT]
 * (or [TitleBarHitZone.MAX_BUTTON] when marked as maximize button for Win11 Snap Layouts) so they
 * always receive mouse events cleanly instead of initiating a window drag.
 */
object TitleBarHitTest {

	fun classify(
		cursorScreenX: Float,
		cursorScreenY: Float,
		windowX: Float,
		windowY: Float,
		windowWidth: Float,
		windowHeight: Float,
		titleBarHeightPx: Float,
		resizeBorderPx: Float,
		allowResize: Boolean,
		interactiveRects: List<TitleBarInteractiveRect>,
	): TitleBarHitZone {
		if (cursorScreenX < windowX || cursorScreenX >= windowX + windowWidth ||
			cursorScreenY < windowY || cursorScreenY >= windowY + windowHeight
		) {
			return TitleBarHitZone.CLIENT
		}

		if (allowResize) {
			val nearLeft = cursorScreenX < windowX + resizeBorderPx
			val nearRight = cursorScreenX >= windowX + windowWidth - resizeBorderPx
			val nearTop = cursorScreenY < windowY + resizeBorderPx
			val nearBottom = cursorScreenY >= windowY + windowHeight - resizeBorderPx
			when {
				nearTop && nearLeft -> return TitleBarHitZone.TOP_LEFT
				nearTop && nearRight -> return TitleBarHitZone.TOP_RIGHT
				nearBottom && nearLeft -> return TitleBarHitZone.BOTTOM_LEFT
				nearBottom && nearRight -> return TitleBarHitZone.BOTTOM_RIGHT
				nearLeft -> return TitleBarHitZone.LEFT
				nearRight -> return TitleBarHitZone.RIGHT
				nearTop -> return TitleBarHitZone.TOP
				nearBottom -> return TitleBarHitZone.BOTTOM
			}
		}

		if (cursorScreenY < windowY + titleBarHeightPx) {
			for (rect in interactiveRects) {
				if (rect.contains(cursorScreenX, cursorScreenY)) {
					return if (rect.isMaximizeButton) TitleBarHitZone.MAX_BUTTON else TitleBarHitZone.CLIENT
				}
			}
			return TitleBarHitZone.CAPTION
		}

		return TitleBarHitZone.CLIENT
	}
}

/**
 * Thread-safe per-frame registry of screen-space rectangles occupied by ImGui controls inside the
 * custom titlebar. Cleared at frame start and populated during titlebar rendering.
 */
class InteractiveRectRegistry {
	private val pending = ArrayList<TitleBarInteractiveRect>(32)
	private val published = CopyOnWriteArrayList<TitleBarInteractiveRect>()

	@Volatile
	var titleBarHeightPx: Float = 32f

	@Volatile
	var resizeBorderPx: Float = 6f

	@Volatile
	var allowResize: Boolean = true

	fun beginFrame(titleBarHeightPx: Float, resizeBorderPx: Float, allowResize: Boolean) {
		pending.clear()
		this.titleBarHeightPx = titleBarHeightPx
		this.resizeBorderPx = resizeBorderPx
		this.allowResize = allowResize
	}

	fun register(minX: Float, minY: Float, maxX: Float, maxY: Float, isMaximizeButton: Boolean = false) {
		pending.add(TitleBarInteractiveRect(minX, minY, maxX, maxY, isMaximizeButton))
	}

	fun commitFrame() {
		published.clear()
		published.addAll(pending)
	}

	fun snapshot(): List<TitleBarInteractiveRect> = published.toList()

	fun classify(
		cursorScreenX: Float,
		cursorScreenY: Float,
		windowX: Float,
		windowY: Float,
		windowWidth: Float,
		windowHeight: Float,
	): TitleBarHitZone = TitleBarHitTest.classify(
		cursorScreenX = cursorScreenX,
		cursorScreenY = cursorScreenY,
		windowX = windowX,
		windowY = windowY,
		windowWidth = windowWidth,
		windowHeight = windowHeight,
		titleBarHeightPx = titleBarHeightPx,
		resizeBorderPx = resizeBorderPx,
		allowResize = allowResize,
		interactiveRects = published,
	)
}

/**
 * Unified custom frameless titlebar adapter across Windows (DWM + `WNDPROC` subclass + `WM_NCHITTEST`),
 * macOS (`NSWindow` full-size content view + traffic-light inset), and Linux (CSD resize/drag fallback).
 */
class CustomTitleBarSupport(
	private val glfwWindow: Long,
	val interactiveRects: InteractiveRectRegistry,
	private val modeController: WindowModeController,
	private val onRequestMaximizeToggle: () -> Unit = { modeController.toggleMaximize() },
) : AutoCloseable {

	private var win32Host: Win32FramelessTitleBar? = null
	private var macInstalled: Boolean = false
	private val linuxCsd = LinuxCsdHandler(glfwWindow, interactiveRects, modeController)

	val leftSafeInsetDp: Float
		get() = when {
			HostPlatform.current == HostPlatform.MACOS &&
				modeController.currentMode != WindowMode.FULLSCREEN -> MAC_TRAFFIC_LIGHT_INSET_DP
			else -> 0f
		}

	fun install(darkTheme: Boolean) {
		when (HostPlatform.current) {
			HostPlatform.WINDOWS -> {
				if (win32Host == null) {
					win32Host = Win32FramelessTitleBar.install(
						glfwWindow = glfwWindow,
						interactiveRects = interactiveRects,
						modeController = modeController,
						onDoubleClickCaption = onRequestMaximizeToggle,
					)
				}
				win32Host?.setDarkMode(darkTheme)
			}
			HostPlatform.MACOS -> {
				if (!macInstalled) {
					macInstalled = MacFramelessTitleBar.install(glfwWindow)
				}
			}
			HostPlatform.LINUX -> Unit
		}
	}

	fun setDarkTheme(darkTheme: Boolean) {
		win32Host?.setDarkMode(darkTheme)
	}

	fun setDocumentEdited(edited: Boolean) {
		if (HostPlatform.current == HostPlatform.MACOS) {
			MacFramelessTitleBar.setDocumentEdited(glfwWindow, edited)
		}
	}

	/**
	 * Drives Linux CSD drag/resize interactions from the GLFW main loop when running on Linux.
	 * On Windows and macOS, the OS handles window movement and resizing natively.
	 */
	fun updateFrame() {
		if (HostPlatform.current == HostPlatform.LINUX) {
			linuxCsd.update()
		}
	}

	override fun close() {
		win32Host?.close()
		win32Host = null
	}

	companion object {
		const val MAC_TRAFFIC_LIGHT_INSET_DP = 78f
	}
}

/**
 * Windows 10/11 borderless DWM frame with `SetWindowLongPtrW` subclassing for native Snap, shadow,
 * rounded corners, and `WM_NCHITTEST` interactive-rect exclusion.
 */
internal class Win32FramelessTitleBar private constructor(
	private val hwnd: Pointer,
	private val glfwWindow: Long,
	private val interactiveRects: InteractiveRectRegistry,
	private val modeController: WindowModeController,
	private val onDoubleClickCaption: () -> Unit,
) : AutoCloseable {

	private var origWndProc: Pointer? = null
	// Keep a strong reference to prevent GC of the native JNA callback while subclassed.
	private val wndProcCallback: WndProcCallback = object : WndProcCallback {
		override fun callback(hwnd: Pointer, msg: Int, wParam: Long, lParam: Long): Long =
			handleMessage(hwnd, msg, wParam, lParam)
	}

	private fun installSubclass() {
		// Ensure WS_THICKFRAME | WS_CAPTION | WS_MINIMIZEBOX | WS_MAXIMIZEBOX so Windows Snap,
		// Aero Shake, and DWM shadow work on a GLFW_DECORATED=false window.
		val style = Pointer.nativeValue(User32.INSTANCE.GetWindowLongPtrW(hwnd, GWL_STYLE))
		val desired = style or WS_THICKFRAME or WS_CAPTION or WS_MINIMIZEBOX or WS_MAXIMIZEBOX or WS_SYSMENU
		if (desired != style) {
			User32.INSTANCE.SetWindowLongPtrW(hwnd, GWL_STYLE, Pointer.createConstant(desired))
		}

		// Extend DWM 1px margin so Windows renders the native drop shadow around the borderless window.
		val margins = Dwmapi.Margins(0, 0, 1, 0)
		runCatching { Dwmapi.INSTANCE.DwmExtendFrameIntoClientArea(hwnd, margins) }
		val roundPref = IntByReference(DWMWCP_ROUND)
		runCatching { Dwmapi.INSTANCE.DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, roundPref.pointer, 4) }

		val callbackPtr = com.sun.jna.CallbackReference.getFunctionPointer(wndProcCallback)
		origWndProc = User32.INSTANCE.SetWindowLongPtrW(hwnd, GWLP_WNDPROC, callbackPtr)
		User32.INSTANCE.SetWindowPos(
			hwnd,
			null,
			0,
			0,
			0,
			0,
			SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER or SWP_FRAMECHANGED or SWP_NOACTIVATE,
		)
	}

	fun setDarkMode(dark: Boolean) {
		val value = IntByReference(if (dark) 1 else 0)
		runCatching { Dwmapi.INSTANCE.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, value.pointer, 4) }
	}

	private fun handleMessage(h: Pointer, msg: Int, wParam: Long, lParam: Long): Long {
		when (msg) {
			WM_NCCALCSIZE -> {
				if (wParam != 0L) {
					// If Windows itself zoomed the window (e.g. Win+Up / Snap), inset client rect so it
					// stays inside the monitor work area without clipping behind the screen edge.
					if (User32.INSTANCE.IsZoomed(h) != 0) {
						val params = NcCalcSizeParams(Pointer.createConstant(lParam))
						val cx = User32.INSTANCE.GetSystemMetrics(SM_CXFRAME) + User32.INSTANCE.GetSystemMetrics(SM_CXPADDEDBORDER)
						val cy = User32.INSTANCE.GetSystemMetrics(SM_CYFRAME) + User32.INSTANCE.GetSystemMetrics(SM_CXPADDEDBORDER)
						params.rgrc0.left += cx
						params.rgrc0.right -= cx
						params.rgrc0.top += cy
						params.rgrc0.bottom -= cy
						params.write()
					}
					return 0L
				}
			}

			WM_NCHITTEST -> {
				val screenX = (lParam and 0xFFFFL).toShort().toFloat()
				val screenY = ((lParam ushr 16) and 0xFFFFL).toShort().toFloat()
				val winRect = WinRect()
				if (User32.INSTANCE.GetWindowRect(h, winRect) != 0) {
					val allowResize = modeController.currentMode == WindowMode.WINDOWED && User32.INSTANCE.IsZoomed(h) == 0
					val zone = TitleBarHitTest.classify(
						cursorScreenX = screenX,
						cursorScreenY = screenY,
						windowX = winRect.left.toFloat(),
						windowY = winRect.top.toFloat(),
						windowWidth = (winRect.right - winRect.left).toFloat(),
						windowHeight = (winRect.bottom - winRect.top).toFloat(),
						titleBarHeightPx = interactiveRects.titleBarHeightPx,
						resizeBorderPx = interactiveRects.resizeBorderPx,
						allowResize = allowResize,
						interactiveRects = interactiveRects.snapshot(),
					)
					// If an ImGui popup/menu is open or mouse is dragging inside ImGui, treat caption as client
					// when returning MAX_BUTTON -> let ImGui handle clicks unless Windows Snap flyout is desired.
					return when (zone) {
						TitleBarHitZone.MAX_BUTTON -> TitleBarHitZone.CLIENT.win32Code.toLong()
						else -> zone.win32Code.toLong()
					}
				}
			}

			WM_NCLBUTTONDBLCLK -> {
				if (wParam.toInt() == TitleBarHitZone.CAPTION.win32Code) {
					onDoubleClickCaption()
					return 0L
				}
			}
		}

		val prev = origWndProc
		return if (prev != null) User32.INSTANCE.CallWindowProcW(prev, h, msg, wParam, lParam)
		else User32.INSTANCE.DefWindowProcW(h, msg, wParam, lParam)
	}

	override fun close() {
		val prev = origWndProc ?: return
		origWndProc = null
		runCatching { User32.INSTANCE.SetWindowLongPtrW(hwnd, GWLP_WNDPROC, prev) }
	}

	private interface WndProcCallback : StdCallLibrary.StdCallCallback {
		fun callback(hwnd: Pointer, msg: Int, wParam: Long, lParam: Long): Long
	}

	@Structure.FieldOrder("left", "top", "right", "bottom")
	class WinRect : Structure() {
		@JvmField var left: Int = 0
		@JvmField var top: Int = 0
		@JvmField var right: Int = 0
		@JvmField var bottom: Int = 0
	}

	@Structure.FieldOrder("rgrc0", "rgrc1", "rgrc2", "lppos")
	class NcCalcSizeParams(p: Pointer) : Structure(p) {
		@JvmField var rgrc0: WinRect = WinRect()
		@JvmField var rgrc1: WinRect = WinRect()
		@JvmField var rgrc2: WinRect = WinRect()
		@JvmField var lppos: Pointer? = null

		init {
			read()
		}
	}

	@Suppress("FunctionName")
	private interface User32 : StdCallLibrary {
		fun GetWindowLongPtrW(hwnd: Pointer, nIndex: Int): Pointer?
		fun SetWindowLongPtrW(hwnd: Pointer, nIndex: Int, dwNewLong: Pointer?): Pointer?
		fun CallWindowProcW(lpPrevWndFunc: Pointer, hwnd: Pointer, msg: Int, wParam: Long, lParam: Long): Long
		fun DefWindowProcW(hwnd: Pointer, msg: Int, wParam: Long, lParam: Long): Long
		fun GetWindowRect(hwnd: Pointer, lpRect: WinRect): Int
		fun SetWindowPos(hwnd: Pointer, insertAfter: Pointer?, x: Int, y: Int, cx: Int, cy: Int, flags: Int): Int
		fun IsZoomed(hwnd: Pointer): Int
		fun GetSystemMetrics(nIndex: Int): Int

		companion object {
			val INSTANCE: User32 = Native.load("user32", User32::class.java)
		}
	}

	@Suppress("FunctionName")
	private interface Dwmapi : Library {
		@Structure.FieldOrder("cxLeftWidth", "cxRightWidth", "cyTopHeight", "cyBottomHeight")
		class Margins(
			@JvmField var cxLeftWidth: Int,
			@JvmField var cxRightWidth: Int,
			@JvmField var cyTopHeight: Int,
			@JvmField var cyBottomHeight: Int,
		) : Structure()

		fun DwmExtendFrameIntoClientArea(hwnd: Pointer, margins: Margins): Int
		fun DwmSetWindowAttribute(hwnd: Pointer, attr: Int, attrValue: Pointer, attrSize: Int): Int

		companion object {
			val INSTANCE: Dwmapi = Native.load("dwmapi", Dwmapi::class.java)
		}
	}

	companion object {
		private const val GWLP_WNDPROC = -4
		private const val GWL_STYLE = -16
		private const val WS_CAPTION = 0x00C00000L
		private const val WS_SYSMENU = 0x00080000L
		private const val WS_THICKFRAME = 0x00040000L
		private const val WS_MINIMIZEBOX = 0x00020000L
		private const val WS_MAXIMIZEBOX = 0x00010000L
		private const val WM_NCCALCSIZE = 0x0083
		private const val WM_NCHITTEST = 0x0084
		private const val WM_NCLBUTTONDBLCLK = 0x00A3
		private const val SM_CXFRAME = 32
		private const val SM_CYFRAME = 33
		private const val SM_CXPADDEDBORDER = 92
		private const val SWP_NOSIZE = 0x0001
		private const val SWP_NOMOVE = 0x0002
		private const val SWP_NOZORDER = 0x0004
		private const val SWP_NOACTIVATE = 0x0010
		private const val SWP_FRAMECHANGED = 0x0020
		private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
		private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
		private const val DWMWCP_ROUND = 2

		fun install(
			glfwWindow: Long,
			interactiveRects: InteractiveRectRegistry,
			modeController: WindowModeController,
			onDoubleClickCaption: () -> Unit,
		): Win32FramelessTitleBar? {
			if (HostPlatform.current != HostPlatform.WINDOWS || glfwWindow == 0L) return null
			val hwndValue = runCatching { GLFWNativeWin32.glfwGetWin32Window(glfwWindow) }.getOrDefault(0L)
			if (hwndValue == 0L) return null
			return runCatching {
				Win32FramelessTitleBar(
					hwnd = Pointer.createConstant(hwndValue),
					glfwWindow = glfwWindow,
					interactiveRects = interactiveRects,
					modeController = modeController,
					onDoubleClickCaption = onDoubleClickCaption,
				).apply { installSubclass() }
			}.getOrNull()
		}
	}
}

/**
 * macOS `NSWindow` full-size content view configuration via `libobjc` so native traffic lights
 * sit cleanly inside our custom ImGui titlebar.
 */
internal object MacFramelessTitleBar {
	private const val NS_WINDOW_STYLE_MASK_FULL_SIZE_CONTENT_VIEW = 1L shl 15
	private const val NS_WINDOW_TITLE_HIDDEN = 1L

	@Suppress("FunctionName")
	private interface ObjC : Library {
		fun sel_registerName(name: String): Pointer?
		fun objc_msgSend(receiver: Pointer, selector: Pointer): Long
		fun objc_msgSend(receiver: Pointer, selector: Pointer, arg1: Long): Long
		fun objc_msgSend(receiver: Pointer, selector: Pointer, arg1: Boolean): Long
	}

	private val objc: ObjC? by lazy {
		if (HostPlatform.current != HostPlatform.MACOS) null
		else runCatching { Native.load("objc", ObjC::class.java) }.getOrNull()
	}

	fun install(glfwWindow: Long): Boolean {
		val api = objc ?: return false
		if (glfwWindow == 0L) return false
		val nsWinPtr = runCatching { GLFWNativeCocoa.glfwGetCocoaWindow(glfwWindow) }.getOrDefault(0L)
		if (nsWinPtr == 0L) return false
		val nsWin = Pointer.createConstant(nsWinPtr)
		return runCatching {
			val selStyleMask = api.sel_registerName("styleMask") ?: return false
			val selSetStyleMask = api.sel_registerName("setStyleMask:") ?: return false
			val selSetTransparent = api.sel_registerName("setTitlebarAppearsTransparent:") ?: return false
			val selSetTitleVis = api.sel_registerName("setTitleVisibility:") ?: return false
			val selSetMovableBg = api.sel_registerName("setMovableByWindowBackground:") ?: return false

			val mask = api.objc_msgSend(nsWin, selStyleMask)
			api.objc_msgSend(nsWin, selSetStyleMask, mask or NS_WINDOW_STYLE_MASK_FULL_SIZE_CONTENT_VIEW)
			api.objc_msgSend(nsWin, selSetTransparent, true)
			api.objc_msgSend(nsWin, selSetTitleVis, NS_WINDOW_TITLE_HIDDEN)
			api.objc_msgSend(nsWin, selSetMovableBg, false)
			true
		}.getOrDefault(false)
	}

	fun setDocumentEdited(glfwWindow: Long, edited: Boolean) {
		val api = objc ?: return
		if (glfwWindow == 0L) return
		val nsWinPtr = runCatching { GLFWNativeCocoa.glfwGetCocoaWindow(glfwWindow) }.getOrDefault(0L)
		if (nsWinPtr == 0L) return
		val nsWin = Pointer.createConstant(nsWinPtr)
		runCatching {
			val sel = api.sel_registerName("setDocumentEdited:") ?: return
			api.objc_msgSend(nsWin, sel, edited)
		}
	}
}

/**
 * Linux CSD drag-move & border-resize handler for undecorated GLFW windows when X11/Wayland WM
 * decorations are disabled.
 */
internal class LinuxCsdHandler(
	private val glfwWindow: Long,
	private val interactiveRects: InteractiveRectRegistry,
	private val modeController: WindowModeController,
) {
	private var activeZone: TitleBarHitZone? = null
	private var pressCursorScreenX = 0f
	private var pressCursorScreenY = 0f
	private var pressWinX = 0
	private var pressWinY = 0
	private var pressWinW = 0
	private var pressWinH = 0
	private var wasMouseDown = false

	fun update() {
		if (glfwWindow == 0L) return
		val mx = DoubleArray(1)
		val my = DoubleArray(1)
		val wx = IntArray(1)
		val wy = IntArray(1)
		val ww = IntArray(1)
		val wh = IntArray(1)
		GLFW.glfwGetCursorPos(glfwWindow, mx, my)
		GLFW.glfwGetWindowPos(glfwWindow, wx, wy)
		GLFW.glfwGetWindowSize(glfwWindow, ww, wh)

		val cursorScreenX = wx[0] + mx[0].toFloat()
		val cursorScreenY = wy[0] + my[0].toFloat()
		val mouseDown = GLFW.glfwGetMouseButton(glfwWindow, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS

		if (mouseDown && !wasMouseDown) {
			val zone = interactiveRects.classify(
				cursorScreenX = cursorScreenX,
				cursorScreenY = cursorScreenY,
				windowX = wx[0].toFloat(),
				windowY = wy[0].toFloat(),
				windowWidth = ww[0].toFloat(),
				windowHeight = wh[0].toFloat(),
			)
			if (zone != TitleBarHitZone.CLIENT && zone != TitleBarHitZone.MAX_BUTTON) {
				if (zone == TitleBarHitZone.CAPTION && modeController.currentMode != WindowMode.WINDOWED) {
					modeController.restoreForDrag(cursorScreenX.toInt(), cursorScreenY.toInt())
					GLFW.glfwGetWindowPos(glfwWindow, wx, wy)
					GLFW.glfwGetWindowSize(glfwWindow, ww, wh)
				}
				activeZone = zone
				pressCursorScreenX = cursorScreenX
				pressCursorScreenY = cursorScreenY
				pressWinX = wx[0]
				pressWinY = wy[0]
				pressWinW = ww[0]
				pressWinH = wh[0]
			}
		} else if (!mouseDown) {
			activeZone = null
		}
		wasMouseDown = mouseDown

		val zone = activeZone ?: return
		val dx = (cursorScreenX - pressCursorScreenX).toInt()
		val dy = (cursorScreenY - pressCursorScreenY).toInt()
		when (zone) {
			TitleBarHitZone.CAPTION -> GLFW.glfwSetWindowPos(glfwWindow, pressWinX + dx, pressWinY + dy)
			TitleBarHitZone.LEFT -> resizeFromLeft(dx)
			TitleBarHitZone.RIGHT -> GLFW.glfwSetWindowSize(glfwWindow, (pressWinW + dx).coerceAtLeast(320), pressWinH)
			TitleBarHitZone.TOP -> resizeFromTop(dy)
			TitleBarHitZone.BOTTOM -> GLFW.glfwSetWindowSize(glfwWindow, pressWinW, (pressWinH + dy).coerceAtLeast(240))
			TitleBarHitZone.TOP_LEFT -> { resizeFromLeft(dx); resizeFromTop(dy) }
			TitleBarHitZone.TOP_RIGHT -> {
				GLFW.glfwSetWindowSize(glfwWindow, (pressWinW + dx).coerceAtLeast(320), pressWinH)
				resizeFromTop(dy)
			}
			TitleBarHitZone.BOTTOM_LEFT -> {
				resizeFromLeft(dx)
				GLFW.glfwSetWindowSize(glfwWindow, pressWinW, (pressWinH + dy).coerceAtLeast(240))
			}
			TitleBarHitZone.BOTTOM_RIGHT -> GLFW.glfwSetWindowSize(
				glfwWindow,
				(pressWinW + dx).coerceAtLeast(320),
				(pressWinH + dy).coerceAtLeast(240),
			)
			else -> Unit
		}
	}

	private fun resizeFromLeft(dx: Int) {
		val newW = (pressWinW - dx).coerceAtLeast(320)
		val appliedDx = pressWinW - newW
		GLFW.glfwSetWindowPos(glfwWindow, pressWinX + appliedDx, pressWinY)
		GLFW.glfwSetWindowSize(glfwWindow, newW, pressWinH)
	}

	private fun resizeFromTop(dy: Int) {
		val newH = (pressWinH - dy).coerceAtLeast(240)
		val appliedDy = pressWinH - newH
		GLFW.glfwSetWindowPos(glfwWindow, pressWinX, pressWinY + appliedDy)
		GLFW.glfwSetWindowSize(glfwWindow, pressWinW, newH)
	}
}
