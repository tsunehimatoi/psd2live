package io.github.psd2live.ui.imgui.platform

import org.lwjgl.PointerBuffer
import org.lwjgl.glfw.GLFWNativeCocoa
import org.lwjgl.glfw.GLFWNativeWin32
import org.lwjgl.glfw.GLFWNativeX11
import org.lwjgl.system.MemoryStack
import org.lwjgl.util.nfd.NFDFilterItem
import org.lwjgl.util.nfd.NFDOpenDialogArgs
import org.lwjgl.util.nfd.NFDPathSetEnum
import org.lwjgl.util.nfd.NFDPickFolderArgs
import org.lwjgl.util.nfd.NFDSaveDialogArgs
import org.lwjgl.util.nfd.NFDWindowHandle
import org.lwjgl.util.nfd.NativeFileDialog
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** File extension filter item for native dialogs (e.g. `FileFilter("PSD / Layout", "psd,json,zip")`). */
data class FileFilter(
	val name: String,
	val spec: String,
)

/**
 * Native OS file and folder picker built on LWJGL's `lwjgl-nfd` (NFD-Extended), without AWT/Swing.
 * Guards against re-entrant dialog opens and attaches the native parent window handle when provided.
 */
object NativeFileDialogs {

	private val picking = AtomicBoolean(false)

	@Volatile
	private var initialized = false

	val isOpen: Boolean get() = picking.get()

	@Synchronized
	fun ensureInitialized(): Boolean {
		if (initialized) return true
		initialized = NativeFileDialog.NFD_Init() == NativeFileDialog.NFD_OKAY
		return initialized
	}

	@Synchronized
	fun shutdown() {
		if (!initialized) return
		NativeFileDialog.NFD_Quit()
		initialized = false
	}

	/** Opens a single-file selection dialog and returns the normalized path or null on cancel/error. */
	fun openFile(
		glfwWindow: Long = 0L,
		filters: List<FileFilter> = emptyList(),
		defaultPath: String? = null,
	): String? {
		if (!picking.compareAndSet(false, true)) return null
		try {
			if (!ensureInitialized()) return null
			MemoryStack.stackPush().use { stack ->
				val outPath = stack.mallocPointer(1)
				val args = NFDOpenDialogArgs.calloc(stack)
				populateFilters(stack, filters)?.let { filterBuf ->
					args.filterList(filterBuf)
				}
				defaultPath?.takeIf { it.isNotBlank() }?.let { args.defaultPath(stack.UTF8(it)) }
				bindParentWindow(args.parentWindow(), glfwWindow)
				val res = NativeFileDialog.NFD_OpenDialog_With(outPath, args)
				return consumeSinglePath(res, outPath)
			}
		} finally {
			picking.set(false)
		}
	}

	/** Opens a multi-file selection dialog and returns normalized paths (empty if cancelled). */
	fun openMultipleFiles(
		glfwWindow: Long = 0L,
		filters: List<FileFilter> = emptyList(),
		defaultPath: String? = null,
	): List<String> {
		if (!picking.compareAndSet(false, true)) return emptyList()
		try {
			if (!ensureInitialized()) return emptyList()
			MemoryStack.stackPush().use { stack ->
				val outPathSet = stack.mallocPointer(1)
				val args = NFDOpenDialogArgs.calloc(stack)
				populateFilters(stack, filters)?.let { filterBuf ->
					args.filterList(filterBuf)
				}
				defaultPath?.takeIf { it.isNotBlank() }?.let { args.defaultPath(stack.UTF8(it)) }
				bindParentWindow(args.parentWindow(), glfwWindow)
				val res = NativeFileDialog.NFD_OpenDialogMultiple_With(outPathSet, args)
				if (res != NativeFileDialog.NFD_OKAY) return emptyList()
				val pathSet = outPathSet.get(0)
				if (pathSet == 0L) return emptyList()
				val paths = ArrayList<String>()
				val enumerator = NFDPathSetEnum.calloc(stack)
				try {
					if (NativeFileDialog.NFD_PathSet_GetEnum(pathSet, enumerator) == NativeFileDialog.NFD_OKAY) {
						val itemPtr = stack.mallocPointer(1)
						while (NativeFileDialog.NFD_PathSet_EnumNext(enumerator, itemPtr) == NativeFileDialog.NFD_OKAY) {
							val ptr = itemPtr.get(0)
							if (ptr == 0L) break
							try {
								val raw = org.lwjgl.system.MemoryUtil.memUTF8(ptr)
								paths += normalizePath(raw)
							} finally {
								NativeFileDialog.NFD_PathSet_FreePath(ptr)
							}
						}
					}
				} finally {
					NativeFileDialog.NFD_PathSet_FreeEnum(enumerator)
					NativeFileDialog.NFD_PathSet_Free(pathSet)
				}
				return paths
			}
		} finally {
			picking.set(false)
		}
	}

	/** Opens a native save dialog and ensures [ensureExtension] when provided. */
	fun saveFile(
		glfwWindow: Long = 0L,
		filters: List<FileFilter> = emptyList(),
		defaultPath: String? = null,
		defaultName: String? = null,
		ensureExtension: String? = null,
	): String? {
		if (!picking.compareAndSet(false, true)) return null
		try {
			if (!ensureInitialized()) return null
			MemoryStack.stackPush().use { stack ->
				val outPath = stack.mallocPointer(1)
				val args = NFDSaveDialogArgs.calloc(stack)
				populateFilters(stack, filters)?.let { filterBuf ->
					args.filterList(filterBuf)
				}
				defaultPath?.takeIf { it.isNotBlank() }?.let { args.defaultPath(stack.UTF8(it)) }
				defaultName?.takeIf { it.isNotBlank() }?.let { args.defaultName(stack.UTF8(it)) }
				bindParentWindow(args.parentWindow(), glfwWindow)
				val res = NativeFileDialog.NFD_SaveDialog_With(outPath, args)
				val chosen = consumeSinglePath(res, outPath) ?: return null
				return if (ensureExtension.isNullOrBlank()) chosen else ensureFileExtension(chosen, ensureExtension)
			}
		} finally {
			picking.set(false)
		}
	}

	/** Opens a native folder selection dialog. */
	fun pickFolder(
		glfwWindow: Long = 0L,
		defaultPath: String? = null,
	): String? {
		if (!picking.compareAndSet(false, true)) return null
		try {
			if (!ensureInitialized()) return null
			MemoryStack.stackPush().use { stack ->
				val outPath = stack.mallocPointer(1)
				val args = NFDPickFolderArgs.calloc(stack)
				defaultPath?.takeIf { it.isNotBlank() }?.let { args.defaultPath(stack.UTF8(it)) }
				bindParentWindow(args.parentWindow(), glfwWindow)
				val res = NativeFileDialog.NFD_PickFolder_With(outPath, args)
				return consumeSinglePath(res, outPath)
			}
		} finally {
			picking.set(false)
		}
	}

	internal fun ensureFileExtension(path: String, extension: String): String {
		val cleanExt = extension.trim().removePrefix(".")
		if (cleanExt.isEmpty()) return path
		return if (path.endsWith(".$cleanExt", ignoreCase = true)) path else "$path.$cleanExt"
	}

	internal fun normalizePath(raw: String): String =
		runCatching { Path.of(raw).toAbsolutePath().normalize().toString() }.getOrDefault(raw)

	private fun populateFilters(stack: MemoryStack, filters: List<FileFilter>): NFDFilterItem.Buffer? {
		if (filters.isEmpty()) return null
		val buffer = NFDFilterItem.calloc(filters.size, stack)
		for (i in filters.indices) {
			val item = filters[i]
			buffer[i].name(stack.UTF8(item.name)).spec(stack.UTF8(item.spec))
		}
		return buffer
	}

	private fun consumeSinglePath(result: Int, outPath: PointerBuffer): String? {
		if (result != NativeFileDialog.NFD_OKAY) return null
		val ptr = outPath.get(0)
		if (ptr == 0L) return null
		return try {
			normalizePath(org.lwjgl.system.MemoryUtil.memUTF8(ptr))
		} finally {
			NativeFileDialog.NFD_FreePath(ptr)
		}
	}

	private fun bindParentWindow(handle: NFDWindowHandle, glfwWindow: Long) {
		if (glfwWindow == 0L) {
			handle.type(NativeFileDialog.NFD_WINDOW_HANDLE_TYPE_UNSET.toLong()).handle(0L)
			return
		}
		val os = HostPlatform.current
		when (os) {
			HostPlatform.WINDOWS -> {
				val hwnd = runCatching { GLFWNativeWin32.glfwGetWin32Window(glfwWindow) }.getOrDefault(0L)
				if (hwnd != 0L) {
					handle.type(NativeFileDialog.NFD_WINDOW_HANDLE_TYPE_WINDOWS.toLong()).handle(hwnd)
					return
				}
			}
			HostPlatform.MACOS -> {
				val nsWindow = runCatching { GLFWNativeCocoa.glfwGetCocoaWindow(glfwWindow) }.getOrDefault(0L)
				if (nsWindow != 0L) {
					handle.type(NativeFileDialog.NFD_WINDOW_HANDLE_TYPE_COCOA.toLong()).handle(nsWindow)
					return
				}
			}
			HostPlatform.LINUX -> {
				val x11Window = runCatching { GLFWNativeX11.glfwGetX11Window(glfwWindow) }.getOrDefault(0L)
				if (x11Window != 0L) {
					handle.type(NativeFileDialog.NFD_WINDOW_HANDLE_TYPE_X11.toLong()).handle(x11Window)
					return
				}
			}
		}
		handle.type(NativeFileDialog.NFD_WINDOW_HANDLE_TYPE_UNSET.toLong()).handle(0L)
	}
}
