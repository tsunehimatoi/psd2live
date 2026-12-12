package io.github.psd2live.ui.utils

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Window
import javax.swing.RootPaneContainer

/**
 * Configures native Windows 11 DWM chrome (rounded corners, dark/light mode, border & caption color) and AWT
 * backing colors so opaque undecorated/custom-chrome OpenGL windows never show square corners or a white top seam.
 */
internal object WindowsWindowChrome {
	private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
	private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
	private const val DWMWA_BORDER_COLOR = 34
	private const val DWMWA_CAPTION_COLOR = 35

	private const val DWMWCP_DONOTROUND = 1
	private const val DWMWCP_ROUND = 2
	private const val DWMWA_COLOR_NONE = 0xFFFFFFFE.toInt()

	private val isWindows = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)

	@Suppress("FunctionName")
	private interface DwmApi : Library {
		fun DwmSetWindowAttribute(hwnd: Pointer, dwAttribute: Int, pvAttribute: IntByReference, cbAttribute: Int): Int
	}

	private val dwmapi: DwmApi? by lazy {
		if (!isWindows) return@lazy null
		runCatching { Native.load("dwmapi", DwmApi::class.java) }.getOrNull()
	}

	/** Converts `0xAARRGGBB` into Windows `COLORREF` (`0x00BBGGRR`). */
	internal fun toColorRef(argb: Int): Int {
		val r = (argb ushr 16) and 0xFF
		val g = (argb ushr 8) and 0xFF
		val b = argb and 0xFF
		return (b shl 16) or (g shl 8) or r
	}

	private fun syncSwingBackgrounds(component: Component, color: Color) {
		component.background = color
		if (component is RootPaneContainer) {
			component.rootPane?.background = color
			component.contentPane?.background = color
		}
		if (component is Container) {
			for (i in 0 until component.componentCount) {
				val child = component.getComponent(i)
				if (child is org.jetbrains.skiko.SkiaLayer || child is Container) {
					syncSwingBackgrounds(child, color)
				}
			}
		}
	}

	/**
	 * Applies Swing backing colors and (on Windows) DWM attributes to [window]. Must be called on the EDT.
	 * Returns `true` when Windows DWM rounded corners were successfully applied for [rounded] == true.
	 */
	fun apply(
		window: Window,
		rounded: Boolean,
		darkTheme: Boolean,
		windowBackgroundArgb: Int,
		borderArgb: Int,
		transparent: Boolean,
	): Boolean {
		if (transparent || !window.isDisplayable) return false
		val awtBg = Color(windowBackgroundArgb, false)
		runCatching { syncSwingBackgrounds(window, awtBg) }

		val api = dwmapi ?: return false
		val hwnd = runCatching { Native.getWindowPointer(window) }.getOrNull() ?: return false
		if (Pointer.nativeValue(hwnd) == 0L) return false

		val darkVal = IntByReference(if (darkTheme) 1 else 0)
		runCatching { api.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, darkVal, 4) }

		val captionVal = IntByReference(toColorRef(windowBackgroundArgb))
		runCatching { api.DwmSetWindowAttribute(hwnd, DWMWA_CAPTION_COLOR, captionVal, 4) }

		val borderVal = IntByReference(if (rounded) toColorRef(borderArgb) else DWMWA_COLOR_NONE)
		runCatching { api.DwmSetWindowAttribute(hwnd, DWMWA_BORDER_COLOR, borderVal, 4) }

		val cornerVal = IntByReference(if (rounded) DWMWCP_ROUND else DWMWCP_DONOTROUND)
		val cornerHr = runCatching { api.DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, cornerVal, 4) }
			.getOrDefault(-1)
		return rounded && cornerHr == 0
	}
}
