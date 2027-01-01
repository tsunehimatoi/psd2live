/** Per-view GPU render targets, Skia snapshot wrapping, and per-context resource registry. */
package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.BackendTexture
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ContentChangeMode
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL14
import org.lwjgl.opengl.GL15
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL21
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GL31
import org.lwjgl.opengl.GL32
import org.lwjgl.opengl.GL33
import org.lwjgl.opengl.GLCapabilities

/** What a view drew last: [image] holds it in its top-left [width] × [height] texels. */
class GpuFrame internal constructor(
	val image: Image,
	val width: Int,
	val height: Int,
	val presentation: io.github.psd2live.util.PresentationFrame? = null,
)

/**
 * How a view's frame is antialiased ([CanvasAntialiasing]): drawn into a target of [samples] per pixel and resolved,
 * or at [scale] times the size and averaged down. The drawer sees the larger viewport only through [scale].
 */
data class TargetQuality(val samples: Int = 0, val scale: Int = 1) {
	companion object {
		val NONE = TargetQuality()
		fun of(antialiasing: CanvasAntialiasing) = TargetQuality(antialiasing.samples, antialiasing.scale)
	}
}

/**
 * Where a drawer draws: [framebuffer] (bound on OpenGL), whose viewport is [scale] times the frame's size, with
 * [samples] per pixel (0 single-sampled), or [nativeTarget] on Metal / Direct3D 12 (where MSAA/SSAA scaling is
 * handled inside `p2l_gpu_target_ensure` + `p2l_gpu_draw_*`).
 */
class DrawTarget internal constructor(
	val framebuffer: Int,
	val scale: Int,
	val samples: Int,
	internal val nativeTarget: P2lRuntime.GpuDevice.GpuTarget? = null,
	internal val nativeTargetInfo: P2lRuntime.GpuTargetInfo? = null,
) {
	/** Optional in-place software overlay pass run on the readback premultiplied RGBA8 pixels in software mode. */
	internal var softwareOverlayPostProcess: ((rgbaAddress: Long, rgbaBytes: ByteArray?, width: Int, height: Int) -> Unit)? = null

	companion object {
		/** The framebuffer bound now, drawn at its own size: for tests and tools drawing into their own. */
		fun bound(): DrawTarget = DrawTarget(GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING), 1, 0)
	}
}

/**
 * A view's render target in Skia's own context:
 * - Standard path ([nativeDevice] != null, across Metal, Direct3D 12, OpenGL 3.3, and headless Software):
 *   a native `P2lGpuTarget` whose resolved single-sampled texture/FBO is wrapped zero-readback via
 *   [BackendRenderTarget.makeMetal] / [BackendRenderTarget.makeDirect3D] / [BackendRenderTarget.makeGL]
 *   and snapshotted on the same GPU queue/context into a Skia [Image].
 * - Legacy Cubism SDK compatibility OpenGL path ([bottomUp] == true): a minimal GL FBO + vertical-flip blit
 *   dedicated to the optional official `live2d_renderer` OpenGL bridge.
 */
internal class GpuTarget(
	private val coreProfile: Boolean,
	private val nativeDevice: P2lRuntime.GpuDevice? = null,
	private val ownerResources: GpuResources? = null,
	private val overlayRenderer: DesktopHostNative.OverlayRenderer? = null,
) {
	private var texture = 0
	private var depthStencil = 0
	private var framebuffer = 0
	private var scene = 0
	private var sceneFramebuffer = 0
	private var capacityWidth = 0
	private var capacityHeight = 0
	private var image: Image? = null
	private var drawn: GpuFrame? = null

	private var nativeTarget: P2lRuntime.GpuDevice.GpuTarget? = null
	private var nativeBackendRenderTarget: BackendRenderTarget? = null
	private var nativeSurface: Surface? = null
	private var nativeTexturePtr: Long = 0L
	private var nativeFramebufferId: Int = 0
	private var nativeFormat: Int = 0
	private var nativeSkiaReadPending: Boolean = false
	private var lastSkia: DirectContext? = null

	/**
	 * Binds a cleared target of [width] × [height] for [draw]: the unified native GPU target on Metal / Direct3D 12 /
	 * OpenGL 3.3 / Software, or with [bottomUp] (compatibility OpenGL only) the flipped Cubism SDK scene FBO.
	 */
	fun render(
		skia: DirectContext,
		width: Int,
		height: Int,
		bottomUp: Boolean,
		wanted: TargetQuality = TargetQuality.NONE,
		presentation: io.github.psd2live.util.PresentationFrame? = null,
		draw: (DrawTarget) -> Unit,
	): GpuFrame? {
		if (!bottomUp) {
			val dev = checkNotNull(nativeDevice) {
				"GPU canvas rendering requires a native p2l_runtime GpuDevice"
			}
			return renderNative(dev, skia, width, height, wanted, presentation, draw)
		}
		check(nativeDevice == null || nativeDevice.backend == P2lRuntime.GPU_BACKEND_OPENGL) {
			"Official Cubism SDK OpenGL renderer requires an OpenGL window (use p2lrt Cubism Host or switch Graphics API to OpenGL)"
		}
		return renderCubismOpenGl(skia, width, height, presentation, draw)
	}

	private fun renderCubismOpenGl(
		skia: DirectContext,
		width: Int,
		height: Int,
		presentation: io.github.psd2live.util.PresentationFrame?,
		draw: (DrawTarget) -> Unit,
	): GpuFrame {
		val w = width.coerceAtLeast(1)
		val h = height.coerceAtLeast(1)
		drawn = null
		ownerResources?.restoreDefaults()
		ensure(w, h)
		if (sceneFramebuffer == 0) createScene()
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, sceneFramebuffer)
		GL11.glViewport(0, 0, w, h)
		GL11.glDisable(GL11.GL_SCISSOR_TEST)
		GL11.glColorMask(true, true, true, true)
		GL11.glStencilMask(0xff)
		GL11.glClearColor(0f, 0f, 0f, 0f)
		GL11.glClearStencil(0)
		GL11.glClear(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_DEPTH_BUFFER_BIT or GL11.GL_STENCIL_BUFFER_BIT)
		// The default vertex array, emptied of what Skia left on it: Cubism's renderer draws from client-side arrays
		// there, and a buffer still bound (or an attribute still enabled) would make it read Skia's buffers instead.
		cleanDefaultVertexArray(coreProfile)
		GL20.glUseProgram(0)
		draw(DrawTarget(sceneFramebuffer, 1, 0))
		// glBlitFramebuffer obeys GL_SCISSOR_TEST and GL_COLOR_MASK: clear anything the drawer left enabled.
		GL11.glDisable(GL11.GL_SCISSOR_TEST)
		GL11.glColorMask(true, true, true, true)
		GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, sceneFramebuffer)
		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer)
		GL30.glBlitFramebuffer(0, 0, w, h, 0, h, w, 0, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST)
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
		val adopted = image ?: BackendTexture.makeGL(capacityWidth, capacityHeight, false, texture, GL11.GL_TEXTURE_2D, GL11.GL_RGBA8).use { backend ->
			Image.adoptTextureFrom(skia, backend, SurfaceOrigin.TOP_LEFT, ColorType.RGBA_8888)
		}.also { image = it }
		return GpuFrame(adopted, w, h, presentation).also { drawn = it }
	}

	private fun renderNative(
		dev: P2lRuntime.GpuDevice,
		skia: DirectContext,
		width: Int,
		height: Int,
		wanted: TargetQuality,
		presentation: io.github.psd2live.util.PresentationFrame?,
		draw: (DrawTarget) -> Unit,
	): GpuFrame {
		val w = width.coerceAtLeast(1)
		val h = height.coerceAtLeast(1)
		drawn = null
		if (needsNativeSkiaReadFlush(dev.backend)) {
			// Flush and submit any recorded Skia reads/copies across all targets on the shared GPU queue/context
			// before p2l_gpu records/submits a new render pass or retires `resolve_tex`/`resolve_res` on resize.
			ownerResources?.flushPendingNativeSkiaReads()
			if (nativeSkiaReadPending) {
				flushSkiaReadForBackend(dev.backend, skia)
				nativeSkiaReadPending = false
			}
		}
		val tgt = nativeTarget ?: dev.createTarget().also { nativeTarget = it }
		val effective = refused.limit(wanted)
		val info = tgt.ensure(w, h, effective.samples, effective.scale) ?: run {
			if (effective != TargetQuality.NONE) {
				refused.refuse(effective)
				System.err.println("Canvas antialiasing (${effective.samples} samples, scale ${effective.scale}) unavailable, drawing without it")
				tgt.ensure(w, h, 0, 1)
			} else null
		} ?: error("Render target $w x $h failed: out of memory")

		val glFbId = if (dev.backend == P2lRuntime.GPU_BACKEND_OPENGL) tgt.glFramebuffer() else 0
		if (dev.backend == P2lRuntime.GPU_BACKEND_OPENGL) {
			check(glFbId != 0) { "OpenGL native target has no resolve framebuffer" }
		}
		val nativeTargetChanged = info.nativeTexture != nativeTexturePtr ||
			info.capacityWidth != capacityWidth ||
			info.capacityHeight != capacityHeight ||
			info.nativeFormat != nativeFormat
		if (dev.backend == P2lRuntime.GPU_BACKEND_D3D12 && nativeTargetChanged) {
			if (nativeTexturePtr != 0L && nativeTexturePtr != info.nativeTexture) {
				overlayRenderer?.notifyD3d12State(nativeTexturePtr, 0)
			}
			overlayRenderer?.notifyD3d12State(info.nativeTexture, 0)
		}

		// `tgt` encapsulates effective MSAA/SSAA internally inside `p2l_gpu_draw_*`, so callers draw in logical frame pixels (scale = 1).
		val drawTarget = DrawTarget(glFbId, 1, 0, tgt, info)
		draw(drawTarget)
		if (dev.backend == P2lRuntime.GPU_BACKEND_OPENGL) {
			// Rust OpenGlBackend (and optional desktop-host overlay) just issued raw OpenGL commands on the shared
			// context; invalidate Skia's GL state cache before wrapping/snapshotting the resolve FBO.
			skia.resetGLAll()
		}

		val snapshot: Image = if (dev.backend == P2lRuntime.GPU_BACKEND_SOFTWARE) {
			image?.close()
			image = null
			val bitmap = Bitmap()
			bitmap.allocPixels(ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
			val pixmap = checkNotNull(bitmap.peekPixels())
			try {
				if (pixmap.rowBytes == w * 4 && pixmap.addr != 0L) {
					check(tgt.readPixelsToAddress(w, h, pixmap.addr)) { "Software GPU target readback failed" }
					drawTarget.softwareOverlayPostProcess?.invoke(pixmap.addr, null, w, h)
				} else {
					val bytes = checkNotNull(tgt.readPixels(w, h)) { "Software GPU target readback failed" }
					drawTarget.softwareOverlayPostProcess?.invoke(0L, bytes, w, h)
					bitmap.installPixels(bitmap.imageInfo, bytes, w * 4)
				}
			} finally {
				pixmap.close()
			}
			bitmap.notifyPixelsChanged()
			bitmap.setImmutable()
			Image.makeFromBitmap(bitmap).also { bitmap.close(); image = it }
		} else {
			if (nativeSurface == null || nativeTargetChanged || glFbId != nativeFramebufferId) {
				image?.close(); image = null
				nativeSurface?.close(); nativeSurface = null
				nativeBackendRenderTarget?.close(); nativeBackendRenderTarget = null
				val brt = when (dev.backend) {
					P2lRuntime.GPU_BACKEND_METAL ->
						BackendRenderTarget.makeMetal(info.capacityWidth, info.capacityHeight, info.nativeTexture)
					P2lRuntime.GPU_BACKEND_D3D12 ->
						BackendRenderTarget.makeDirect3D(info.capacityWidth, info.capacityHeight, info.nativeTexture, info.nativeFormat, 1, 1)
					P2lRuntime.GPU_BACKEND_OPENGL ->
						BackendRenderTarget.makeGL(info.capacityWidth, info.capacityHeight, 0, 0, glFbId, info.nativeFormat)
					else -> error("Unsupported native GPU backend id: ${dev.backend}")
				}
				val colorFormat = if (dev.backend == P2lRuntime.GPU_BACKEND_METAL) {
					SurfaceColorFormat.BGRA_8888
				} else {
					SurfaceColorFormat.RGBA_8888
				}
				val surf = Surface.makeFromBackendRenderTarget(
					skia,
					brt,
					SurfaceOrigin.TOP_LEFT,
					colorFormat,
					null,
					null,
				) ?: run {
					brt.close()
					error("Render target ${info.capacityWidth} x ${info.capacityHeight} Skia wrap failed")
				}
				nativeBackendRenderTarget = brt
				nativeSurface = surf
				nativeTexturePtr = info.nativeTexture
				nativeFramebufferId = glFbId
				capacityWidth = info.capacityWidth
				capacityHeight = info.capacityHeight
				nativeFormat = info.nativeFormat
			}
			image?.close()
			image = null
			val surf = checkNotNull(nativeSurface)
			surf.notifyContentWillChange(ContentChangeMode.DISCARD)
			val snap = checkNotNull(surf.makeImageSnapshot(0, 0, w, h)) {
				"Render target $w x $h snapshot failed: out of memory"
			}
			if (dev.backend == P2lRuntime.GPU_BACKEND_D3D12) {
				// Skia's `makeImageSnapshot` transitions wrapped D3D12 render targets explicitly to `COPY_SOURCE` (0x800)
				// and keeps `GrD3DResourceState` in `COPY_SOURCE` across subsequent snapshots.
				tgt.notifyNativeState(D3D12_RESOURCE_STATE_COPY_SOURCE)
				overlayRenderer?.notifyD3d12State(info.nativeTexture, D3D12_RESOURCE_STATE_COPY_SOURCE)
			}
			if (needsNativeSkiaReadFlush(dev.backend)) {
				if (ownerResources != null) {
					ownerResources.markNativeSkiaReadPending()
				} else {
					nativeSkiaReadPending = true
				}
				lastSkia = skia
			}
			image = snap
			snap
		}
		return GpuFrame(snapshot, w, h, presentation).also { drawn = it }
	}

	/** The last frame drawn, while its texture stands. */
	val last: GpuFrame? get() = drawn

	/** The last frame's pixels, top row first, premultiplied RGBA; for the development tools only. */
	fun pixels(): Triple<Int, Int, ByteArray>? {
		val frame = drawn ?: return null
		val nat = nativeTarget
		if (nat != null) {
			val backend = nativeDevice?.backend
			if (backend != null && needsNativeSkiaReadFlush(backend)) {
				ownerResources?.flushPendingNativeSkiaReads()
				if (nativeSkiaReadPending) {
					runBestEffort("GpuTarget.flushSkiaRead") {
						lastSkia?.let { flushSkiaReadForBackend(backend, it) }
					}
					nativeSkiaReadPending = false
				}
			}
			val out = nat.readPixels(frame.width, frame.height) ?: return null
			return Triple(frame.width, frame.height, out)
		}
		val buffer = org.lwjgl.system.MemoryUtil.memAlloc(capacityWidth * capacityHeight * 4)
		try {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture)
			GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1)
			GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buffer)
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
			val out = ByteArray(frame.width * frame.height * 4)
			for (y in 0 until frame.height) {
				buffer.position(y * capacityWidth * 4)
				buffer.get(out, y * frame.width * 4, frame.width * 4)
			}
			return Triple(frame.width, frame.height, out)
		} finally {
			org.lwjgl.system.MemoryUtil.memFree(buffer)
		}
	}

	private fun ensure(width: Int, height: Int) {
		if (framebuffer != 0 && width <= capacityWidth && height <= capacityHeight) return
		val newWidth = roundUp(maxOf(width, capacityWidth))
		val newHeight = roundUp(maxOf(height, capacityHeight))
		dispose()
		clearGlErrors()
		capacityWidth = newWidth
		capacityHeight = newHeight
		try {
			texture = colorTexture()
			depthStencil = GL30.glGenRenderbuffers()
			GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, depthStencil)
			GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH24_STENCIL8, capacityWidth, capacityHeight)
			GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, 0)
			framebuffer = framebuffer(texture)
			// Out of memory only sets an error, and the framebuffer can still read as complete.
			val error = GL11.glGetError()
			if (error != GL11.GL_NO_ERROR) {
				error("Render target $capacityWidth x $capacityHeight failed: GL error 0x${Integer.toHexString(error)}")
			}
		} catch (failure: Throwable) {
			dispose()
			throw failure
		}
	}

	private fun createScene() {
		val created = colorTexture()
		try {
			sceneFramebuffer = framebuffer(created)
			scene = created
		} catch (failure: Throwable) {
			GL11.glDeleteTextures(created)
			throw failure
		}
	}

	private fun framebuffer(color: Int): Int {
		val id = GL30.glGenFramebuffers()
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, id)
		GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, color, 0)
		GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_RENDERBUFFER, depthStencil)
		val status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER)
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
		if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
			GL30.glDeleteFramebuffers(id)
			error("Render target incomplete: 0x${Integer.toHexString(status)}")
		}
		return id
	}

	private fun colorTexture(): Int {
		val id = GL11.glGenTextures()
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, id)
		GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, capacityWidth, capacityHeight, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L)
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
		return id
	}

	/** Frees everything; an adopted texture goes with its image (its context is current: this runs in a turn). */
	fun dispose() {
		drawn = null
		if (nativeTarget != null || nativeSurface != null || nativeBackendRenderTarget != null) {
			val backend = nativeDevice?.backend
			if (backend != null && needsNativeSkiaReadFlush(backend)) {
				ownerResources?.flushPendingNativeSkiaReads()
				if (nativeSkiaReadPending) {
					runBestEffort("GpuTarget.disposeFlushSkiaRead") {
						lastSkia?.let { flushSkiaReadForBackend(backend, it) }
					}
				}
			}
			nativeSkiaReadPending = false
			lastSkia = null
			image.closeQuietly()
			image = null
			nativeSurface.closeQuietly()
			nativeSurface = null
			nativeBackendRenderTarget.closeQuietly()
			nativeBackendRenderTarget = null
			if (backend == P2lRuntime.GPU_BACKEND_D3D12 && nativeTexturePtr != 0L) {
				overlayRenderer?.notifyD3d12State(nativeTexturePtr, 0)
			}
			nativeTarget.closeQuietly()
			nativeTarget = null
			nativeTexturePtr = 0L
			nativeFramebufferId = 0
			nativeFormat = 0
			capacityWidth = 0
			capacityHeight = 0
		}
		val adopted = image
		image = null
		if (adopted != null) adopted.close() else if (texture != 0) GL11.glDeleteTextures(texture)
		if (scene != 0) GL11.glDeleteTextures(scene)
		if (framebuffer != 0) GL30.glDeleteFramebuffers(framebuffer)
		if (sceneFramebuffer != 0) GL30.glDeleteFramebuffers(sceneFramebuffer)
		if (depthStencil != 0) GL30.glDeleteRenderbuffers(depthStencil)
		texture = 0; scene = 0; framebuffer = 0; sceneFramebuffer = 0; depthStencil = 0
		capacityWidth = 0; capacityHeight = 0
	}

	/** Drops managed references when the owning Skia context is already gone (cannot call glDelete* or close GPU Skia wrappers). */
	fun disposeWithoutContext() {
		drawn = null
		nativeSkiaReadPending = false
		lastSkia = null
		DeadContextRetainer.retain(image)
		image = null
		DeadContextRetainer.retain(nativeSurface)
		nativeSurface = null
		DeadContextRetainer.retain(nativeBackendRenderTarget)
		nativeBackendRenderTarget = null
		if (nativeDevice?.backend == P2lRuntime.GPU_BACKEND_D3D12 && nativeTexturePtr != 0L) {
			overlayRenderer?.notifyD3d12State(nativeTexturePtr, 0)
		}
		if (nativeDevice?.backend != P2lRuntime.GPU_BACKEND_OPENGL) {
			nativeTarget.closeQuietly()
		}
		nativeTarget = null
		nativeTexturePtr = 0L
		nativeFramebufferId = 0
		nativeFormat = 0
		texture = 0; scene = 0; framebuffer = 0; sceneFramebuffer = 0; depthStencil = 0
		capacityWidth = 0; capacityHeight = 0
	}

	private fun roundUp(value: Int) = ((value.coerceAtLeast(1) + 63) / 64) * 64

	private companion object {
		const val D3D12_RESOURCE_STATE_COPY_SOURCE: Int = 0x800

		/** What this GPU could not make, shared by every target: tried once, not again every frame. */
		val refused = RefusedQuality()
	}
}

/** The fewest samples, and the smallest scale, a GPU could not make a target with; from there up is not tried again. */
internal class RefusedQuality {
	@Volatile private var samplesFrom = Int.MAX_VALUE
	@Volatile private var scaleFrom = Int.MAX_VALUE

	fun limit(wanted: TargetQuality): TargetQuality {
		val samples = wanted.samples.takeIf { it in 2 until samplesFrom } ?: 0
		val scale = wanted.scale.takeIf { it in 2 until scaleFrom } ?: 1
		return if (samples == 0 && scale == 1) TargetQuality.NONE else TargetQuality(samples, scale)
	}

	fun refuse(quality: TargetQuality) {
		if (quality.samples > 1) samplesFrom = minOf(samplesFrom, quality.samples)
		if (quality.scale > 1) scaleFrom = minOf(scaleFrom, quality.scale)
	}
}

/** Drops the GL errors earlier calls left, so the next check reads only what follows. */
internal fun clearGlErrors() {
	repeat(8) { if (GL11.glGetError() == GL11.GL_NO_ERROR) return }
}

/** Unbinds the VAO and array buffer; clears VAO 0's state only where a compatibility profile permits it. */
internal fun cleanDefaultVertexArray(
	coreProfile: Boolean,
	caps: GLCapabilities? = runCatching { GL.getCapabilities() }.getOrNull(),
) {
	if (caps == null || caps.OpenGL30) GL30.glBindVertexArray(0)
	GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0)
	// VAO 0 has no editable element/attribute state in a core profile. Our core renderers bind their own VAOs.
	if (coreProfile) return
	GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0)
	val hasDivisor = caps == null || caps.OpenGL33
	for (attribute in 0 until 16) {
		GL20.glDisableVertexAttribArray(attribute)
		if (hasDivisor) GL33.glVertexAttribDivisor(attribute, 0)
	}
}

/**
 * Whether [backend] requires flushing Skia's deferred GPU reads (`makeImageSnapshot` / `drawImageRect`) before
 * `p2l_gpu` overwrites or destroys a shared native resolve texture/render target.
 */
internal fun needsNativeSkiaReadFlush(backend: Int): Boolean =
	backend == P2lRuntime.GPU_BACKEND_D3D12 ||
		backend == P2lRuntime.GPU_BACKEND_METAL ||
		backend == P2lRuntime.GPU_BACKEND_OPENGL

/**
 * Flushes and submits Skia's deferred GPU commands for [backend] without blocking the CPU.
 * On OpenGL, resets Skia's cached GL state beforehand so Skia re-establishes bindings cleanly after `p2l_gpu`.
 */
internal fun flushSkiaReadForBackend(
	backend: Int,
	resetGl: () -> Unit,
	flush: () -> Unit,
	submit: (Boolean) -> Unit,
): Boolean {
	if (!needsNativeSkiaReadFlush(backend)) return false
	if (backend == P2lRuntime.GPU_BACKEND_OPENGL) {
		resetGl()
	}
	flush()
	submit(false)
	return true
}

internal fun flushSkiaReadForBackend(backend: Int, skia: DirectContext): Boolean {
	if (skia.isClosed) return false
	return flushSkiaReadForBackend(
		backend = backend,
		resetGl = { skia.resetGLAll() },
		flush = { skia.flush() },
		submit = { syncCpu -> skia.submit(syncCpu) },
	)
}

/**
 * A per-[GpuResources] service holding GPU-backed Skia objects that must be retained in [DeadContextRetainer]
 * rather than closed or dropped to GC when [WindowGpu.dispose] runs after Skiko already destroyed the GPU context.
 */
internal interface ContextBoundService : AutoCloseable {
	/** Drops references without closing GPU-backed Skia wrappers when the owning context is already dead. */
	fun closeWithoutContext()
}

/**
 * What one Skia context holds for the renderer: a target per view, the editing canvas renderer, and objects
 * other parts keep per context (the p2lrt renderer and its rigs). Touched only inside [WindowGpu.turn].
 */
class GpuResources internal constructor(private val gpu: WindowGpu) {
	private val targets = HashMap<String, GpuTarget>()
	private val services = HashMap<Any, AutoCloseable>()
	private var canvas: NativeCanvasRenderer? = null
	private var sharedTextures: SharedPageTextureRegistry? = null
	private var recordingWindowFrame = false
	internal var activeNativeTarget: P2lRuntime.GpuDevice.GpuTarget? = null
		private set
	private var nativeSkiaReadPending = false

	internal val nativeGpu: P2lRuntime.GpuDevice? get() = gpu.nativeGpu
	internal val desktopOverlay: DesktopHostNative.OverlayRenderer? get() = gpu.desktopOverlay

	internal fun sharedPageTextures(): SharedPageTextureRegistry =
		sharedTextures ?: run {
			val dev = checkNotNull(nativeGpu) { "Native GPU device is not initialized" }
			SharedPageTextureRegistry(
				uploadFn = { img, mip, filt -> NativePageTextures.upload(dev, img, mip, filt) },
				freeFn = dev::freeTexture,
			).also { sharedTextures = it }
		}

	internal fun markNativeSkiaReadPending() {
		nativeSkiaReadPending = true
	}

	internal fun hasPendingNativeSkiaReadForTest(): Boolean = nativeSkiaReadPending

	internal fun flushPendingNativeSkiaReads(): Boolean {
		if (!nativeSkiaReadPending) return false
		nativeSkiaReadPending = false
		val backend = nativeGpu?.backend ?: return false
		if (!needsNativeSkiaReadFlush(backend)) return false
		return runCatching {
			val ctx = gpu.directContext() ?: return@runCatching false
			flushSkiaReadForBackend(backend, ctx)
		}.getOrDefault(false)
	}

	internal fun beginCanvasFrame() {
		recordingWindowFrame = true
	}

	internal fun endCanvasFrame(runCleanup: () -> Unit) {
		recordingWindowFrame = false
		if (canvas?.hasPendingPageHandoff == true) runCleanup()
	}

	internal fun finishPageHandoff() {
		flushPendingNativeSkiaReads()
		canvas?.finishPageHandoff()
	}

	/** Frees all GPU and Skia resources while this context is active. */
	internal fun close() {
		flushPendingNativeSkiaReads()
		targets.values.forEach { runQuietly { it.dispose() } }
		targets.clear()
		canvas.closeQuietly()
		canvas = null
		services.values.forEach { it.closeQuietly() }
		services.clear()
		sharedTextures.closeQuietly()
		sharedTextures = null
	}

	/** Drops references when the owning Skia context is already destroyed and GL/Skia GPU calls are unsafe. */
	internal fun closeWithoutContext() {
		nativeSkiaReadPending = false
		targets.values.forEach { it.disposeWithoutContext() }
		targets.clear()
		for (svc in services.values) {
			if (svc is ContextBoundService) {
				runQuietly { svc.closeWithoutContext() }
			} else if (!gpu.isOpenGl) {
				svc.closeQuietly()
			}
		}
		if (!gpu.isOpenGl) {
			canvas.closeQuietly()
			sharedTextures.closeQuietly()
		} else {
			sharedTextures?.clearWithoutFree()
		}
		canvas = null
		services.clear()
		sharedTextures = null
	}

	internal val skia: DirectContext get() = checkNotNull(gpu.directContext()) { "No Skia context" }

	/** See [WindowGpu.coreProfile]. */
	val coreProfile: Boolean get() = gpu.coreProfile

	/** Whether this window renders with a compatibility OpenGL context (required by official Cubism SDK GL). */
	val compatibilityOpenGl: Boolean get() = gpu.isOpenGl && !gpu.coreProfile

	/** Draws [viewId]'s frame with [draw] (see [GpuTarget.render]). */
	fun render(
		viewId: String,
		width: Int,
		height: Int,
		bottomUp: Boolean,
		quality: TargetQuality = TargetQuality.NONE,
		presentation: io.github.psd2live.util.PresentationFrame? = null,
		draw: (DrawTarget) -> Unit,
	): GpuFrame? {
		val target = targets.getOrPut(viewId) { GpuTarget(coreProfile, nativeGpu, this, desktopOverlay) }
		return target.render(skia, width, height, bottomUp, quality, presentation) { drawTarget ->
			val prev = activeNativeTarget
			activeNativeTarget = drawTarget.nativeTarget
			try {
				draw(drawTarget)
			} finally {
				activeNativeTarget = prev
			}
		}
	}

	/** What [viewId] drew last. */
	fun frame(viewId: String): GpuFrame? = targets[viewId]?.last

	/** [viewId]'s last frame as width, height and top-down premultiplied RGBA; for the development tools only. */
	internal fun pixels(viewId: String): Triple<Int, Int, ByteArray>? = targets[viewId]?.pixels()

	internal val canvasRenderer: NativeCanvasRenderer
		get() = canvas ?: NativeCanvasRenderer(
			checkNotNull(nativeGpu) { "Native GPU device is not initialized" },
			sharedTextures = sharedPageTextures(),
			overlayRenderer = desktopOverlay,
		).also { canvas = it }

	/** This context's [key] object, made on first use and closed with the context's resources. */
	@Suppress("UNCHECKED_CAST")
	fun <T : AutoCloseable> service(key: Any, make: () -> T): T = services.getOrPut(key, make) as T

	fun serviceOrNull(key: Any): AutoCloseable? = services[key]

	fun closeService(key: Any) {
		services.remove(key)?.closeQuietly()
	}

	/** Frees [viewId]'s target and what the editing renderer keeps for it. */
	fun release(viewId: String) {
		flushPendingNativeSkiaReads()
		targets.remove(viewId)?.dispose()
		canvas?.release(viewId, handoffInFrame = recordingWindowFrame)
	}

	/**
	 * Puts the state Skia leaves behind back to GL's defaults: a turn starts from where Skia stopped (its stencil
	 * clip test, sampler objects, pixel buffers, row lengths), and drawers such as Cubism's set only what they use.
	 * Runs at the start of every OpenGL turn (at its end Skia is told to assume everything changed), over the texture
	 * units the drawers use. Capability-guarded so legacy < GL 3.3 drivers cannot crash on null function pointers.
	 */
	internal fun restoreDefaults() {
		if (!gpu.isOpenGl) return
		val caps = runCatching { GL.getCapabilities() }.getOrNull()
		val hasGl30 = caps == null || caps.OpenGL30
		val hasGl31 = caps == null || caps.OpenGL31
		val hasGl32 = caps == null || caps.OpenGL32
		val hasGl33 = caps == null || caps.OpenGL33
		cleanDefaultVertexArray(coreProfile, caps)
		GL20.glUseProgram(0)
		// Clear texture units 0..7 (covering native GPU renderer units 0..6 and Skia's sampler objects).
		for (unit in 0 until 8) {
			GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit)
			if (hasGl33) GL33.glBindSampler(unit, 0)
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
		}
		GL13.glActiveTexture(GL13.GL_TEXTURE0)
		GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0)
		GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0)
		GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4)
		GL11.glPixelStorei(GL12.GL_UNPACK_ROW_LENGTH, 0)
		GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_ROWS, 0)
		GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_PIXELS, 0)
		GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4)
		GL11.glPixelStorei(GL12.GL_PACK_ROW_LENGTH, 0)
		GL11.glPixelStorei(GL12.GL_PACK_SKIP_ROWS, 0)
		GL11.glPixelStorei(GL12.GL_PACK_SKIP_PIXELS, 0)
		GL11.glDisable(GL11.GL_BLEND)
		GL14.glBlendColor(0f, 0f, 0f, 0f)
		GL11.glDisable(GL11.GL_STENCIL_TEST)
		GL11.glDisable(GL11.GL_CULL_FACE)
		GL11.glDisable(GL11.GL_DEPTH_TEST)
		GL11.glDisable(GL11.GL_SCISSOR_TEST)
		GL11.glDisable(GL11.GL_DITHER)
		GL11.glDisable(GL11.GL_COLOR_LOGIC_OP)
		if (hasGl30) {
			GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB)
			GL11.glDisable(GL30.GL_RASTERIZER_DISCARD)
		}
		if (hasGl31) GL11.glDisable(GL31.GL_PRIMITIVE_RESTART)
		// On by default, and what makes a multisampled target antialias; Skia turns it off for its own single-sampled draws.
		GL11.glEnable(GL13.GL_MULTISAMPLE)
		GL11.glDisable(GL13.GL_SAMPLE_ALPHA_TO_COVERAGE)
		GL11.glDisable(GL13.GL_SAMPLE_COVERAGE)
		if (hasGl32) GL11.glDisable(GL32.GL_SAMPLE_MASK)
		GL11.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_FILL)
		GL11.glFrontFace(GL11.GL_CCW)
		GL14.glBlendEquation(GL14.GL_FUNC_ADD)
		GL11.glColorMask(true, true, true, true)
		GL11.glDepthMask(true)
		GL11.glStencilMask(0xff)
		if (hasGl30) GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
	}
}
