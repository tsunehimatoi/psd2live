/** Renders editing canvas and atlas scenes into cached per-view GPU textures inside Skia's context. */
package io.github.psd2live.render

import io.github.psd2live.util.UiThreadDispatch

import java.awt.Window
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The editing canvases' and the texture atlas page's GPU drawing, inside the canvas's own draw: [draw] renders
 * the scene into the view's texture in Skia's context ([WindowGpu.turn]) and returns it for Compose to draw in
 * the same frame. Nothing is queued, read back or reprojected: the frame shown is the scene just built.
 *
 * A view whose scene key did not change draws its last texture without touching GL, so a hover or an overlay
 * redraw costs no GPU work.
 */
internal object CanvasGpu {
	private class Drawn(val key: List<Any?>, val window: WindowGpu, val quality: TargetQuality, val filtering: TextureFiltering)

	private val drawn = ConcurrentHashMap<String, Drawn>()
	/** Frames rendered per view since start, for the development tools. */
	val framesDrawn = ConcurrentHashMap<String, AtomicInteger>()

	private val _failed = androidx.compose.runtime.mutableStateOf(false)

	/**
	 * Whether a GPU draw failed (a driver that cannot make a target or compile a shader, or missing native bindings):
	 * canvases paint in software from then on. Snapshot state, read where canvases decide, so they switch on their next composition.
	 */
	val failed: Boolean get() = _failed.value

	/** Whether canvases in [window] can draw on the GPU (requires an OpenGL 3.3+ Skia context). */
	fun available(window: Window?): Boolean = SkiaGpu.of(window)?.gl33Supported == true

	/**
	 * [viewId]'s frame for [key], rendering [scene] when the key changed; null when [window] has no GPU or is not
	 * the one rendering now (the canvas then paints in software).
	 */
	fun draw(window: Window?, viewId: String, key: List<Any?>, scene: () -> GpuScene): GpuFrame? {
		if (_failed.value) return null
		val gpu = SkiaGpu.of(window)?.takeIf { it.gl33Supported } ?: return null
		val last = drawn[viewId]
		// A change of antialiasing or texture filtering draws the scene again, as a change of the scene does.
		val quality = TargetQuality.of(GraphicsSettings.current.canvasAntialiasing)
		val filtering = GraphicsSettings.current.textureFiltering
		if (last != null && last.window === gpu && last.key == key && last.quality == quality && last.filtering == filtering)
			gpu.resources.frame(viewId)?.let { return it }
		// Thrown out of the window's draw, a failure (including LWJGL LinkageError) would end Skiko's frame loop.
		return try {
			gpu.turn { resources ->
				val built = scene()
				resources.render(viewId, built.width, built.height, bottomUp = false, quality) { target ->
					resources.canvasRenderer.draw(viewId, built, target)
				}?.also {
					drawn[viewId] = Drawn(key, gpu, quality, filtering)
					framesDrawn.getOrPut(viewId) { AtomicInteger() }.incrementAndGet()
				}
			} ?: gpu.resources.frame(viewId)
		} catch (failure: Throwable) {
			if (failure is VirtualMachineError) throw failure
			System.err.println("GPU canvas failed, painting in software: $failure")
			failure.printStackTrace()
			// Never mutate Compose Snapshot state synchronously inside DrawScope.
			val fatal = isFatalGpuFailure(failure)
			if (fatal) {
				UiThreadDispatch.post { _failed.value = true }
				// Canvases paint in software from now on: free what the failed view and every drawn one hold on the GPU,
				// which a closed canvas would otherwise only free for views that once drew.
				gpu.post { it.release(viewId) }
				for (id in drawn.keys.toList()) release(id)
			} else {
				// Transient OOM/target failure: release only the failing view so other views and smaller sizes can recover.
				drawn.remove(viewId)
				gpu.post { it.release(viewId) }
			}
			null
		}
	}

	internal fun isFatalGpuFailure(failure: Throwable): Boolean {
		if (failure is LinkageError) return true
		val msg = failure.message.orEmpty()
		// Shader compile/link or missing core GL support is permanent for the session; transient OOM/target errors can recover.
		if (msg.contains("0x505", ignoreCase = true) || msg.contains("out of memory", ignoreCase = true)) return false
		if (msg.contains("Render target", ignoreCase = true) && !msg.contains("incomplete", ignoreCase = true)) return false
		return true
	}

	/** Forgets [viewId] and frees its GPU objects when its window next renders. */
	fun release(viewId: String) {
		val last = drawn.remove(viewId) ?: return
		last.window.post { it.release(viewId) }
	}
}
