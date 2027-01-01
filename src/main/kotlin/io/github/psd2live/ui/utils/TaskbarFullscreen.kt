/** Notifies the Windows shell via ITaskbarList2 when a native-framed window enters or leaves fullscreen. */
package io.github.psd2live.ui.utils

import io.github.psd2live.util.runBestEffort
import java.awt.Window
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/**
 * Tells the Windows shell that a window is full screen, so the taskbar goes behind it while it is active
 * (ITaskbarList2::MarkFullscreenWindow). The shell guesses this only for a window exactly the monitor's size; a
 * window with its native frame covers the monitor with its invisible resize edges past it, which it does not count.
 */
internal object TaskbarFullscreen {

	private val isWindows = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)

	// The vtable: IUnknown's three, then ITaskbarList's HrInit, AddTab, DeleteTab, ActivateTab, SetActiveAlt.
	private const val HR_INIT = 3L
	private const val MARK_FULLSCREEN_WINDOW = 8L

	private class ComTaskbar(val instance: MemorySegment, val markFullscreen: MethodHandle)

	private fun Arena.allocateGuid(d1: Int, d2: Int, d3: Int, vararg d4: Int): MemorySegment =
		allocate(16L, 4L).apply {
			set(ValueLayout.JAVA_INT, 0L, d1)
			set(ValueLayout.JAVA_SHORT, 4L, d2.toShort())
			set(ValueLayout.JAVA_SHORT, 6L, d3.toShort())
			for (i in 0 until 8) set(ValueLayout.JAVA_BYTE, 8L + i, d4[i].toByte())
		}

	/** The shell's taskbar list, made on the event thread the first time it is needed; null when unavailable. */
	private val taskbar: ComTaskbar? by lazy {
		if (!isWindows) return@lazy null
		runCatching {
			val linker = Linker.nativeLinker()
			val ole32 = SymbolLookup.libraryLookup("ole32", Arena.global())
			val coInitializeEx = linker.downcallHandle(
				ole32.find("CoInitializeEx").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
			)
			val coCreateInstance = linker.downcallHandle(
				ole32.find("CoCreateInstance").orElseThrow(),
				FunctionDescriptor.of(
					ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS,
					ValueLayout.ADDRESS,
					ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS,
					ValueLayout.ADDRESS,
				),
			)
			coInitializeEx.invokeExact(MemorySegment.NULL, 2) as Int // COINIT_APARTMENTTHREADED; already initialized is fine

			val instance = Arena.ofConfined().use { arena ->
				// CLSID_TaskbarList and IID_ITaskbarList2.
				val clsid = arena.allocateGuid(0x56FDF344, 0xFD6D, 0x11D0, 0x95, 0x8A, 0x00, 0x60, 0x97, 0xC9, 0xA0, 0x90)
				val iid = arena.allocateGuid(0x602D4995, 0xB13A, 0x429B, 0xA6, 0x6E, 0x19, 0x35, 0xE4, 0x4F, 0x43, 0x17)
				val outPtr = arena.allocate(ValueLayout.ADDRESS)
				val hr = coCreateInstance.invokeExact(clsid, MemorySegment.NULL, 1 /* CLSCTX_INPROC_SERVER */, iid, outPtr) as Int
				if (hr != 0) return@use MemorySegment.NULL
				outPtr.get(ValueLayout.ADDRESS, 0L)
			}
			if (instance == MemorySegment.NULL) return@runCatching null

			val vtable = instance.reinterpret(ValueLayout.ADDRESS.byteSize()).get(ValueLayout.ADDRESS, 0L)
				.reinterpret((MARK_FULLSCREEN_WINDOW + 1L) * ValueLayout.ADDRESS.byteSize())
			val hrInitFn = vtable.get(ValueLayout.ADDRESS, HR_INIT * ValueLayout.ADDRESS.byteSize())
			val hrInit = linker.downcallHandle(hrInitFn, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
			if ((hrInit.invokeExact(instance) as Int) != 0) return@runCatching null

			val markFn = vtable.get(ValueLayout.ADDRESS, MARK_FULLSCREEN_WINDOW * ValueLayout.ADDRESS.byteSize())
			val markHandle = linker.downcallHandle(
				markFn,
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
			)
			ComTaskbar(instance, markHandle)
		}.getOrNull()
	}

	/** Marks [window] full screen or not; does nothing off Windows or where the shell refuses. Event thread only. */
	fun mark(window: Window, fullscreen: Boolean) {
		if (!window.isDisplayable) return
		val list = taskbar ?: return
		runBestEffort("TaskbarFullscreen.mark") {
			val hwndValue = WindowsWindowChrome.hwndOf(window)
			if (hwndValue == 0L) return
			val _ = list.markFullscreen.invokeExact(list.instance, MemorySegment.ofAddress(hwndValue), if (fullscreen) 1 else 0) as Int
		}
	}
}
