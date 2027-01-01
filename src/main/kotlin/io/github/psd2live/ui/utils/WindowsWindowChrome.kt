/** Configures Windows 11 DWM chrome attributes and Swing backing colors for native OpenGL windows. */
package io.github.psd2live.ui.utils

import io.github.psd2live.util.runBestEffort
import org.lwjgl.system.jawt.JAWT
import org.lwjgl.system.jawt.JAWTFunctions
import org.lwjgl.system.jawt.JAWTWin32DrawingSurfaceInfo
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import javax.swing.RootPaneContainer

/**
 * Configures native Windows 11 DWM chrome (rounded corners, dark/light mode, border & caption color) and AWT
 * backing colors so opaque undecorated/custom-chrome OpenGL windows never show square corners or a white top seam.
 */
internal object WindowsWindowChrome {
	private const val DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 = 19
	private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
	private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
	private const val DWMWA_BORDER_COLOR = 34
	private const val DWMWA_CAPTION_COLOR = 35

	private const val DWMWCP_DONOTROUND = 1
	private const val DWMWCP_ROUND = 2
	private const val DWMWA_COLOR_NONE = 0xFFFFFFFE.toInt()

	private val isWindows = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)

	private val dwmSetWindowAttribute: MethodHandle? by lazy {
		if (!isWindows) return@lazy null
		runCatching {
			val lookup = SymbolLookup.libraryLookup("dwmapi", Arena.global())
			val symbol = lookup.find("DwmSetWindowAttribute").orElse(null) ?: return@runCatching null
			Linker.nativeLinker().downcallHandle(
				symbol,
				FunctionDescriptor.of(
					ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS,
					ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS,
					ValueLayout.JAVA_INT,
				),
			)
		}.getOrNull()
	}

	/** Returns the native Win32 `HWND` for a displayable AWT [window] via JAWT, or `0L` when unavailable. */
	internal fun hwndOf(window: Window): Long {
		if (!isWindows || !window.isDisplayable) return 0L
		return runCatching {
			JAWT.calloc().use { awt ->
				awt.version(JAWTFunctions.JAWT_VERSION_1_4)
				if (!JAWTFunctions.JAWT_GetAWT(awt)) return@use 0L
				val ds = JAWTFunctions.JAWT_GetDrawingSurface(window, awt.GetDrawingSurface()) ?: return@use 0L
				try {
					if ((JAWTFunctions.JAWT_DrawingSurface_Lock(ds, ds.Lock()) and JAWTFunctions.JAWT_LOCK_ERROR) != 0) return@use 0L
					try {
						val dsi = JAWTFunctions.JAWT_DrawingSurface_GetDrawingSurfaceInfo(ds, ds.GetDrawingSurfaceInfo()) ?: return@use 0L
						try {
							JAWTWin32DrawingSurfaceInfo.create(dsi.platformInfo()).hwnd()
						} finally {
							JAWTFunctions.JAWT_DrawingSurface_FreeDrawingSurfaceInfo(dsi, ds.FreeDrawingSurfaceInfo())
						}
					} finally {
						JAWTFunctions.JAWT_DrawingSurface_Unlock(ds, ds.Unlock())
					}
				} finally {
					JAWTFunctions.JAWT_FreeDrawingSurface(ds, awt.FreeDrawingSurface())
				}
			}
		}.getOrDefault(0L)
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
		runBestEffort("WindowsWindowChrome.syncSwingBackgrounds") { syncSwingBackgrounds(window, awtBg) }

		val setAttr = dwmSetWindowAttribute ?: return false
		val hwndValue = hwndOf(window)
		if (hwndValue == 0L) return false
		val hwnd = MemorySegment.ofAddress(hwndValue)

		return Arena.ofConfined().use { arena ->
			val intBuf = arena.allocate(ValueLayout.JAVA_INT)
			fun setInt(attribute: Int, value: Int): Int {
				intBuf.set(ValueLayout.JAVA_INT, 0, value)
				return runCatching { setAttr.invokeExact(hwnd, attribute, intBuf, 4) as Int }.getOrDefault(-1)
			}

			val darkValue = if (darkTheme) 1 else 0
			if (setInt(DWMWA_USE_IMMERSIVE_DARK_MODE, darkValue) != 0) {
				setInt(DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, darkValue)
			}
			setInt(DWMWA_CAPTION_COLOR, toColorRef(windowBackgroundArgb))
			setInt(DWMWA_BORDER_COLOR, if (rounded) toColorRef(borderArgb) else DWMWA_COLOR_NONE)
			val cornerHr = setInt(DWMWA_WINDOW_CORNER_PREFERENCE, if (rounded) DWMWCP_ROUND else DWMWCP_DONOTROUND)
			rounded && cornerHr == 0
		}
	}
}
