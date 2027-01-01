/** Window GPU backend bindings (OpenGL WGL/GLX/GLFW, Metal, and Direct3D 12) shared with Skiko. */
package io.github.psd2live.render

import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import org.jetbrains.skiko.SkiaLayer
import java.lang.reflect.Field

/**
 * Multi-platform window GPU backend binding shared with Skia's own window redrawer:
 * - [GlBinding] (`WindowsOpenGLRedrawer`, `LinuxOpenGLRedrawer`): thread-bound OpenGL 3.3 context (`WGL` / `GLX`).
 * - [MetalBackend] (`MetalRedrawer`): macOS `id<MTLDevice>` + `id<MTLCommandQueue>` shared with Skia on EDT.
 * - [Direct3D12Backend] (`Direct3DRedrawer`): Windows `ID3D12Device*` + `ID3D12CommandQueue*` shared with Skia on EDT.
 */
internal sealed interface WindowBackend {
	enum class GpuApi {
		OPENGL,
		METAL,
		DIRECT3D12,
	}

	val api: GpuApi

	/** Skiko redrawer monitor synchronizing GPU context/queue access with Skiko's draw thread (D3D12 & Metal). */
	val drawLock: Any? get() = null

	fun isCurrent(): Boolean

	fun makeCurrent(): Boolean

	/** macOS native Metal redrawer sharing Skia's `MetalDevice` (`id<MTLDevice>` & `id<MTLCommandQueue>`). */
	class MetalBackend(
		private val layer: SkiaLayer,
		private val redrawer: Any,
		private val handler: Any,
	) : WindowBackend {
		override val api: GpuApi get() = GpuApi.METAL

		override val drawLock: Any? = SkikoInternals.metalDrawLockOf(redrawer)

		override fun isCurrent(): Boolean =
			javax.swing.SwingUtilities.isEventDispatchThread() && runCatching { layer.isDisplayable }.getOrDefault(false)

		override fun makeCurrent(): Boolean = isCurrent()

		fun metalDeviceObj(): Long = SkikoInternals.metalDeviceObjOf(redrawer, handler)
	}

	/** Windows native Direct3D 12 redrawer sharing Skia's `DirectXDevice` (`ID3D12Device*` & `ID3D12CommandQueue*`). */
	class Direct3D12Backend(
		private val layer: SkiaLayer,
		private val redrawer: Any,
	) : WindowBackend {
		override val api: GpuApi get() = GpuApi.DIRECT3D12

		override val drawLock: Any? = SkikoInternals.direct3DDrawLockOf(redrawer)

		override fun isCurrent(): Boolean =
			javax.swing.SwingUtilities.isEventDispatchThread() && runCatching { layer.isDisplayable }.getOrDefault(false)

		override fun makeCurrent(): Boolean = isCurrent()

		fun directXDevicePtr(): Long = SkikoInternals.direct3DDevicePtrOf(redrawer)

		fun expectedHwnd(): Long = SkikoInternals.contentHandleOf(layer)

		fun adapterName(): String? = SkikoInternals.direct3DAdapterNameOf(redrawer)
	}

	companion object {
		val SUPPORTED_REDRAWER_NAMES: Set<String> = setOf(
			"WindowsOpenGLRedrawer",
			"LinuxOpenGLRedrawer",
			"MetalRedrawer",
			"Direct3DRedrawer",
		)

		fun of(layer: SkiaLayer, redrawer: Any, handler: Any): WindowBackend? {
			GlBinding.of(layer, redrawer)?.let { return it }
			return when (redrawer.javaClass.simpleName) {
				"MetalRedrawer" -> {
					if (SkikoInternals.metalDeviceObjOf(redrawer, handler) == 0L) null
					else MetalBackend(layer, redrawer, handler)
				}
				"Direct3DRedrawer" -> {
					if (SkikoInternals.direct3DDevicePtrOf(redrawer) == 0L) null
					else Direct3D12Backend(layer, redrawer)
				}
				else -> null
			}
		}
	}
}

/**
 * How one window's Skia OpenGL context is found current and made current on the calling thread.
 *
 * Skiko renders a frame in two steps: Compose records into a picture (`update`, where canvases draw on the GPU),
 * then the redrawer makes its context current and replays the picture. While Compose records, the context current
 * is the one of the window Skiko drew last, which with several windows (floating panels) need not be this one, so
 * the GPU renderer makes the window's own context current itself before Compose renders ([makeCurrent]).
 */
internal sealed class GlBinding : WindowBackend {
	override val api: WindowBackend.GpuApi get() = WindowBackend.GpuApi.OPENGL

	/** The `HGLRC` or `GLXContext` Skia draws with. */
	abstract val context: Long

	abstract override fun isCurrent(): Boolean

	/** Makes [context] current on the calling thread; true when it is afterwards. */
	abstract override fun makeCurrent(): Boolean

	/** WGL: the window's live `HDC` (read from the redrawer on demand) and its `HGLRC`, switched directly via LWJGL WGL. */
	class Wgl(
		override val context: Long,
		private val redrawer: Any?,
		private val deviceField: Field?,
		private val layer: SkiaLayer?,
		private val staticDevice: Long = 0L,
	) : GlBinding() {
		/** Convenience constructor with a fixed HDC (used by unit tests). */
		constructor(context: Long, device: Long) : this(context, null, null, null, device)

		override fun isCurrent(): Boolean =
			GraphicsSettings.isWindows && runCatching { org.lwjgl.opengl.WGL.wglGetCurrentContext(null) == context }.getOrDefault(false)

		override fun makeCurrent(): Boolean {
			if (isCurrent()) return true
			if (layer != null && !layer.isDisplayable) return false
			val field = deviceField
			val target = redrawer
			val device = if (target != null && field != null) {
				runCatching { field.getLong(target) }.getOrDefault(0L)
			} else staticDevice
			if (device == 0L) return false
			runBestEffort("GlBinding.wglMakeCurrent") { org.lwjgl.opengl.WGL.wglMakeCurrent(null, device, context) }
			return isCurrent()
		}
	}

	/**
	 * GLX. Skiko's redrawer holds the native handle passed to Skiko's `makeCurrent`. Rather than dereferencing
	 * that opaque pointer directly (which risks SIGSEGV if Skiko changes its representation or disposes it),
	 * we record the actual `GLXContext` reported by `glXGetCurrentContext()` once Skiko makes it current.
	 */
	class Glx(private val handle: Long, private val layer: SkiaLayer) : GlBinding() {
		@Volatile private var observedContext: Long = 0L

		override val context: Long
			get() = observedContext.takeIf { it != 0L } ?: handle

		override fun isCurrent(): Boolean {
			val current = runCatching { org.lwjgl.opengl.GLX.glXGetCurrentContext() }.getOrDefault(0L)
			if (current == 0L) return false
			val known = observedContext
			if (known != 0L) return current == known
			return current == handle
		}

		override fun makeCurrent(): Boolean {
			if (isCurrent()) return true
			if (!layer.isDisplayable) return false
			val lock = SkikoInternals.linuxLockDrawingSurface ?: return failed("Skiko's drawing surface lock is unavailable")
			val unlock = SkikoInternals.linuxUnlockDrawingSurface ?: return failed("Skiko's drawing surface unlock is unavailable")
			val switch = SkikoInternals.glxMakeCurrent ?: return failed("Skiko's makeCurrent is unavailable")
			val hardware = runCatching { SkikoInternals.skiaLayerBackedLayerGetter?.invoke(layer) }.getOrNull()
				?: return failed("the window has no hardware layer")
			val surface = try {
				lock.invoke(null, hardware)
			} catch (failure: Exception) {
				return failed("locking the drawing surface failed: ${failure.cause ?: failure}")
			} ?: return failed("the drawing surface is unavailable")
			try {
				switch.invoke(null, surface, handle)
				val current = org.lwjgl.opengl.GLX.glXGetCurrentContext()
				if (current != 0L) observedContext = current
			} catch (failure: Exception) {
				return failed("glXMakeCurrent failed: ${failure.cause ?: failure}")
			} finally {
				runQuietly { unlock.invoke(null, surface) }
			}
			return isCurrent() || failed("the context is still not current")
		}

		private var reported = false

		/** Says once why the context could not be made current: the canvases then paint nothing on the GPU. */
		private fun failed(reason: String): Boolean {
			if (!reported) System.err.println("GPU canvas: cannot make the window's GLX context current, $reason")
			reported = true
			return false
		}
	}

	/** Direct LWJGL/GLFW OpenGL 3.3 context owned by the GLFW main thread (no AWT/Swing or Skiko redrawer). */
	class Glfw(
		val windowHandle: Long,
		private val ownerThread: Thread,
	) : GlBinding() {
		override val context: Long get() = windowHandle

		override fun isCurrent(): Boolean =
			Thread.currentThread() === ownerThread && org.lwjgl.glfw.GLFW.glfwGetCurrentContext() == windowHandle

		override fun makeCurrent(): Boolean {
			if (isCurrent()) return true
			if (Thread.currentThread() !== ownerThread) return false
			org.lwjgl.glfw.GLFW.glfwMakeContextCurrent(windowHandle)
			return isCurrent()
		}
	}

	companion object {
		/** The binding of [redrawer], an OpenGL redrawer of [layer]; null for any other redrawer or before its context exists. */
		fun of(layer: SkiaLayer, redrawer: Any): GlBinding? {
			val type = redrawer.javaClass
			val windows = type.simpleName == "WindowsOpenGLRedrawer"
			if (!windows && type.simpleName != "LinuxOpenGLRedrawer") return null
			val contextField = SkikoInternals.findField(type, "context") ?: return null
			val context = runCatching { contextField.getLong(redrawer) }.getOrDefault(0L)
			if (context == 0L) return null
			if (!windows) return Glx(context, layer)
			val deviceField = SkikoInternals.findField(type, "device")
			return Wgl(context, redrawer, deviceField, layer)
		}
	}
}
