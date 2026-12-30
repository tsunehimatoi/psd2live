package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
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
) {
	companion object {
		/** The framebuffer bound now, drawn at its own size: for tests and tools drawing into their own. */
		fun bound(): DrawTarget = DrawTarget(GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING), 1, 0)
	}
}

/**
 * A view's render target in Skia's own context:
 * - On OpenGL ([nativeDevice] == null): an adopted `GL_RGBA8` texture + FBO + depth-stencil renderbuffer.
 * - On Metal / Direct3D 12 ([nativeDevice] != null): a native `P2lGpuTarget` whose single-sampled resolve texture
 *   (`id<MTLTexture>` or `ID3D12Resource*`) is wrapped zero-readback via [BackendRenderTarget.makeMetal] /
 *   [BackendRenderTarget.makeDirect3D] and snapshotted on the same GPU queue into a Skia [Image].
 */
internal class GpuTarget(
	private val coreProfile: Boolean,
	private val nativeDevice: P2lRuntime.GpuDevice? = null,
	private val ownerResources: GpuResources? = null,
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
	private var quality: QualityBuffer? = null

	private var nativeTarget: P2lRuntime.GpuDevice.GpuTarget? = null
	private var nativeBackendRenderTarget: BackendRenderTarget? = null
	private var nativeSurface: Surface? = null
	private var nativeTexturePtr: Long = 0L
	private var nativeFormat: Int = 0
	private var d3d12SkiaReadPending: Boolean = false
	private var lastSkia: DirectContext? = null

	/**
	 * Binds a cleared framebuffer (or native render target) of [width] × [height] for [draw]: the output itself, whose
	 * first row is the frame's top, or with [bottomUp] (OpenGL only) the scene buffer, copied in flipped.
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
		if (nativeDevice != null) {
			return renderNative(nativeDevice, skia, width, height, bottomUp, wanted, presentation, draw)
		}
		val w = width.coerceAtLeast(1)
		val h = height.coerceAtLeast(1)
		drawn = null
		ensure(w, h)
		if (bottomUp && sceneFramebuffer == 0) createScene()
		val buffer = if (bottomUp) null else qualityBuffer(wanted, w, h)
		val scale = buffer?.scale ?: 1
		val target = buffer?.framebuffer ?: if (bottomUp) sceneFramebuffer else framebuffer
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, target)
		GL11.glViewport(0, 0, w * scale, h * scale)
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
		draw(DrawTarget(target, scale, buffer?.quality?.samples ?: 0))
		if (buffer != null || bottomUp) {
			// glBlitFramebuffer obeys GL_SCISSOR_TEST and GL_COLOR_MASK: clear anything the drawer left enabled.
			GL11.glDisable(GL11.GL_SCISSOR_TEST)
			GL11.glColorMask(true, true, true, true)
		}
		if (buffer != null) {
			// A multisampled buffer resolves at the same size; a larger one averages down (linear at exactly half is a box filter).
			GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, buffer.framebuffer)
			GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer)
			GL30.glBlitFramebuffer(0, 0, w * scale, h * scale, 0, 0, w, h, GL11.GL_COLOR_BUFFER_BIT, if (scale > 1) GL11.GL_LINEAR else GL11.GL_NEAREST)
		}
		if (bottomUp) {
			GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, sceneFramebuffer)
			GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer)
			GL30.glBlitFramebuffer(0, 0, w, h, 0, h, w, 0, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST)
		}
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
		bottomUp: Boolean,
		wanted: TargetQuality,
		presentation: io.github.psd2live.util.PresentationFrame?,
		draw: (DrawTarget) -> Unit,
	): GpuFrame {
		check(!bottomUp) {
			"Official Cubism SDK OpenGL renderer requires an OpenGL window (use p2lrt Cubism Host or switch Graphics API to OpenGL)"
		}
		val w = width.coerceAtLeast(1)
		val h = height.coerceAtLeast(1)
		drawn = null
		if (dev.backend == P2lRuntime.GPU_BACKEND_D3D12) {
			// Flush and submit any recorded Skia CopyTextureRegion across all targets on the shared ID3D12CommandQueue
			// before p2l_gpu records/submits a new render pass or retires `resolve_res` on resize.
			ownerResources?.flushPendingD3d12SkiaReads()
			if (d3d12SkiaReadPending) {
				skia.flush()
				skia.submit(false)
				d3d12SkiaReadPending = false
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

		// `tgt` encapsulates effective MSAA/SSAA internally inside `p2l_gpu_draw_*`, so callers draw in logical frame pixels (scale = 1).
		draw(DrawTarget(0, 1, 0, tgt))

		val snapshot: Image = if (dev.backend == P2lRuntime.GPU_BACKEND_SOFTWARE) {
			image?.close()
			image = null
			val bitmap = Bitmap()
			bitmap.allocPixels(ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
			val pixmap = checkNotNull(bitmap.peekPixels())
			try {
				if (pixmap.rowBytes == w * 4 && pixmap.addr != 0L) {
					check(tgt.readPixelsToAddress(w, h, pixmap.addr)) { "Software GPU target readback failed" }
				} else {
					val bytes = checkNotNull(tgt.readPixels(w, h)) { "Software GPU target readback failed" }
					bitmap.installPixels(bitmap.imageInfo, bytes, w * 4)
				}
			} finally {
				pixmap.close()
			}
			bitmap.notifyPixelsChanged()
			bitmap.setImmutable()
			Image.makeFromBitmap(bitmap).also { bitmap.close(); image = it }
		} else {
			if (nativeSurface == null ||
				info.nativeTexture != nativeTexturePtr ||
				info.capacityWidth != capacityWidth ||
				info.capacityHeight != capacityHeight ||
				info.nativeFormat != nativeFormat
			) {
				image?.close(); image = null
				nativeSurface?.close(); nativeSurface = null
				nativeBackendRenderTarget?.close(); nativeBackendRenderTarget = null
				val brt = when (dev.backend) {
					P2lRuntime.GPU_BACKEND_METAL ->
						BackendRenderTarget.makeMetal(info.capacityWidth, info.capacityHeight, info.nativeTexture)
					P2lRuntime.GPU_BACKEND_D3D12 ->
						BackendRenderTarget.makeDirect3D(info.capacityWidth, info.capacityHeight, info.nativeTexture, info.nativeFormat, 1, 1)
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
				if (ownerResources != null) {
					ownerResources.markD3d12SkiaReadPending()
				} else {
					d3d12SkiaReadPending = true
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
			if (nativeDevice?.backend == P2lRuntime.GPU_BACKEND_D3D12) {
				ownerResources?.flushPendingD3d12SkiaReads()
				if (d3d12SkiaReadPending) {
					runCatching {
						lastSkia?.takeIf { !it.isClosed }?.let {
							it.flush()
							it.submit(false)
						}
					}
					d3d12SkiaReadPending = false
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

	/** The buffer drawn into for a [TargetQuality]: [TargetQuality.scale] times the target's capacity, or multisampled. */
	private class QualityBuffer(val quality: TargetQuality, val width: Int, val height: Int, val framebuffer: Int, val color: Int, val depthStencil: Int) {
		val scale: Int get() = quality.scale
		fun dispose() {
			GL30.glDeleteFramebuffers(framebuffer)
			GL30.glDeleteRenderbuffers(color)
			GL30.glDeleteRenderbuffers(depthStencil)
		}
	}

	/** The buffer for [wanted] (as far as this GPU makes one) covering [w] × [h], made again when either changes. */
	private fun qualityBuffer(wanted: TargetQuality, w: Int, h: Int): QualityBuffer? {
		val effective = refused.limit(wanted)
		if (effective == TargetQuality.NONE) {
			quality?.dispose(); quality = null
			return null
		}
		quality?.let { if (it.quality == effective && it.width >= w * effective.scale && it.height >= h * effective.scale) return it }
		quality?.dispose(); quality = null
		val width = capacityWidth * effective.scale
		val height = capacityHeight * effective.scale
		// Avoid poisoning RefusedQuality globally when a transient huge viewport exceeds GL_MAX_RENDERBUFFER_SIZE.
		val maxSize = GL11.glGetInteger(GL30.GL_MAX_RENDERBUFFER_SIZE)
		if (maxSize > 0 && (width > maxSize || height > maxSize)) return null
		clearGlErrors()
		fun storage(format: Int): Int = GL30.glGenRenderbuffers().also {
			GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, it)
			if (effective.samples > 1) GL30.glRenderbufferStorageMultisample(GL30.GL_RENDERBUFFER, effective.samples, format, width, height)
			else GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, format, width, height)
		}
		val color = storage(GL11.GL_RGBA8)
		val depthStencil = storage(GL30.GL_DEPTH24_STENCIL8)
		GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, 0)
		val id = GL30.glGenFramebuffers()
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, id)
		GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL30.GL_RENDERBUFFER, color)
		GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_RENDERBUFFER, depthStencil)
		val status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER)
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
		val made = QualityBuffer(effective, width, height, id, color, depthStencil)
		val err = GL11.glGetError()
		// A sample count or size past the GPU's limit leaves an error or an incomplete framebuffer, not an exception.
		if (err != GL11.GL_NO_ERROR || status != GL30.GL_FRAMEBUFFER_COMPLETE) {
			made.dispose()
			if (err != GL11.GL_OUT_OF_MEMORY) refused.refuse(effective)
			System.err.println("Canvas antialiasing (${effective.samples} samples, scale ${effective.scale}) unavailable, drawing without it")
			return null
		}
		return made.also { quality = it }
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
		if (nativeDevice != null) {
			if (nativeDevice.backend == P2lRuntime.GPU_BACKEND_D3D12) {
				ownerResources?.flushPendingD3d12SkiaReads()
				if (d3d12SkiaReadPending) {
					runCatching {
						lastSkia?.takeIf { !it.isClosed }?.let {
							it.flush()
							it.submit(false)
						}
					}
				}
			}
			d3d12SkiaReadPending = false
			lastSkia = null
			runCatching { image?.close() }
			image = null
			runCatching { nativeSurface?.close() }
			nativeSurface = null
			runCatching { nativeBackendRenderTarget?.close() }
			nativeBackendRenderTarget = null
			runCatching { nativeTarget?.close() }
			nativeTarget = null
			nativeTexturePtr = 0L
			nativeFormat = 0
			capacityWidth = 0
			capacityHeight = 0
			return
		}
		quality?.dispose()
		quality = null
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
		quality = null
		d3d12SkiaReadPending = false
		lastSkia = null
		DeadContextRetainer.retain(image)
		image = null
		DeadContextRetainer.retain(nativeSurface)
		nativeSurface = null
		DeadContextRetainer.retain(nativeBackendRenderTarget)
		nativeBackendRenderTarget = null
		runCatching { nativeTarget?.close() }
		nativeTarget = null
		nativeTexturePtr = 0L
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

/**
 * Throws, deleting [texture], when allocating it set a GL error: a size past the GPU's limit, or memory it lacks,
 * does not throw, and a texture without pixels would draw as a hole while the frame counts as drawn. Call
 * [clearGlErrors] just before the upload, so an error here is the upload's.
 */
internal fun checkTextureUpload(texture: Int, width: Int, height: Int) {
	val error = GL11.glGetError()
	if (error == GL11.GL_NO_ERROR) return
	GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
	GL11.glDeleteTextures(texture)
	error("Texture $width x $height upload failed: GL error 0x${Integer.toHexString(error)}")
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
 * What one Skia context holds for the renderer: a target per view, the editing canvas renderer, and objects
 * other parts keep per context (the p2lrt renderer and its rigs). Touched only inside [WindowGpu.turn].
 */
class GpuResources internal constructor(private val gpu: WindowGpu) {
	private val targets = HashMap<String, GpuTarget>()
	private val services = HashMap<Any, AutoCloseable>()
	private var canvas: CanvasRenderer? = null
	private var sharedTextures: SharedPageTextureRegistry? = null
	private var recordingWindowFrame = false
	internal var activeNativeTarget: P2lRuntime.GpuDevice.GpuTarget? = null
		private set
	private var d3d12SkiaReadPending = false

	internal val nativeGpu: P2lRuntime.GpuDevice? get() = gpu.nativeGpu

	internal fun sharedPageTextures(): SharedPageTextureRegistry =
		sharedTextures ?: (nativeGpu?.let { dev ->
			SharedPageTextureRegistry(
				uploadFn = { img, mip, filt -> NativePageTextures.upload(dev, img, mip, filt) },
				freeFn = dev::freeTexture,
			)
		} ?: SharedPageTextureRegistry(
			uploadFn = { img, mip, filt -> PageTextures.upload(img, mip, filt) },
			freeFn = GL11::glDeleteTextures,
		)).also { sharedTextures = it }

	internal fun markD3d12SkiaReadPending() {
		d3d12SkiaReadPending = true
	}

	internal fun flushPendingD3d12SkiaReads() {
		if (!d3d12SkiaReadPending) return
		d3d12SkiaReadPending = false
		if (nativeGpu?.backend == P2lRuntime.GPU_BACKEND_D3D12) {
			runCatching {
				gpu.directContext()?.takeIf { !it.isClosed }?.let { ctx ->
					ctx.flush()
					ctx.submit(false)
				}
			}
		}
	}

	internal fun beginCanvasFrame() {
		recordingWindowFrame = true
	}

	internal fun endCanvasFrame(runCleanup: () -> Unit) {
		recordingWindowFrame = false
		if (canvas?.hasPendingPageHandoff == true) runCleanup()
	}

	internal fun finishPageHandoff() {
		flushPendingD3d12SkiaReads()
		canvas?.finishPageHandoff()
	}

	/** Frees all GPU and Skia resources while this context is active. */
	internal fun close() {
		flushPendingD3d12SkiaReads()
		targets.values.forEach { runCatching { it.dispose() } }
		targets.clear()
		runCatching { canvas?.close() }
		canvas = null
		services.values.forEach { runCatching { it.close() } }
		services.clear()
		runCatching { sharedTextures?.close() }
		sharedTextures = null
	}

	/** Drops references when the owning Skia context is already destroyed and GL/Skia GPU calls are unsafe. */
	internal fun closeWithoutContext() {
		d3d12SkiaReadPending = false
		targets.values.forEach { it.disposeWithoutContext() }
		targets.clear()
		if (!gpu.isOpenGl) {
			runCatching { canvas?.close() }
			services.values.forEach { runCatching { it.close() } }
			runCatching { sharedTextures?.close() }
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
		val target = targets.getOrPut(viewId) { GpuTarget(coreProfile, nativeGpu, this) }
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

	internal val canvasRenderer: CanvasRenderer
		get() = canvas ?: (nativeGpu?.let { NativeCanvasRenderer(it, sharedTextures = sharedPageTextures()) }
			?: GlCanvasRenderer(sharedTextures = sharedPageTextures())).also { canvas = it }

	/** This context's [key] object, made on first use and closed with the context's resources. */
	@Suppress("UNCHECKED_CAST")
	fun <T : AutoCloseable> service(key: Any, make: () -> T): T = services.getOrPut(key, make) as T

	fun serviceOrNull(key: Any): AutoCloseable? = services[key]

	fun closeService(key: Any) {
		services.remove(key)?.let { runCatching { it.close() } }
	}

	/** Frees [viewId]'s target and what the editing renderer keeps for it. */
	fun release(viewId: String) {
		flushPendingD3d12SkiaReads()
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
		// Clear texture units 0..7 (covering GlFrameEncoder units 0..6 and Skia's sampler objects).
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
