/**
 * Native GPU renderer for evaluated [P2lRuntime.Rig] previews over `p2l_gpu_draw_rig`.
 */
package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.awt.image.BufferedImage

/**
 * Native GPU renderer for evaluated [P2lRuntime.Rig] instances (`.p2lrt` and `cubism-host` `.moc3` previews)
 * over `p2l_gpu_draw_rig` (macOS Metal, Windows Direct3D 12, OpenGL 3.3, and cross-platform reference software).
 *
 * Dynamic deformed vertices never cross the JVM FFM boundary: `p2l_gpu_draw_rig`
 * reads `P2lRig`'s evaluated geometry, render commands, isolated part composites, dynamic surfaces (`SURF`),
 * and 18×5 blend/alpha modes directly inside `p2l_runtime` and records commands onto the shared native queue.
 */
internal class NativeP2lrtRenderer(
	private val device: P2lRuntime.GpuDevice,
	private val sharedTextures: SharedPageTextureRegistry? = null,
	private val activeTargetProvider: () -> P2lRuntime.GpuDevice.GpuTarget? = { null },
) : AutoCloseable {
	private val ownsRegistry = sharedTextures == null
	private val registry = sharedTextures ?: SharedPageTextureRegistry(
		uploadFn = { img, mip, filt -> NativePageTextures.upload(device, img, mip, filt) },
		freeFn = device::freeTexture,
	)
	private var heldPages: List<BufferedImage> = emptyList()
	private var pageTextureIds: IntArray = IntArray(0)
	private val filtering = NativeFilteringFollower(mipmaps = true)
	private var headlessTarget: P2lRuntime.GpuDevice.GpuTarget? = null

	fun setRig(rig: P2lRuntime.Rig, pages: List<BufferedImage>) = setPages(pages)

	internal fun setPages(pages: List<BufferedImage>) {
		val distinct = ArrayList<BufferedImage>(pages.size)
		for (page in pages) {
			if (distinct.none { it === page }) distinct += page
		}
		NativeCanvasRenderer.acquireAndReleasePages(
			registry = registry,
			prev = heldPages,
			next = distinct,
			mipmaps = true,
			filtering = filtering.current,
		)
		heldPages = distinct
		pageTextureIds = IntArray(pages.size) { index ->
			registry.lookup(pages[index])
		}
	}

	fun draw(
		rig: P2lRuntime.Rig,
		width: Int,
		height: Int,
		scale: Float,
		offsetX: Float,
		offsetY: Float,
		target: P2lRuntime.GpuDevice.GpuTarget? = activeTargetProvider(),
	) {
		val dst = checkNotNull(target) {
			"NativeP2lrtRenderer.draw called outside an active native GpuTarget render pass"
		}
		filtering.follow(device) { pageTextureIds.asSequence().filter { it != 0 }.distinct() }
		check(
			device.drawRig(
				target = dst,
				rig = rig,
				pageTextures = pageTextureIds,
				width = width.coerceAtLeast(1),
				height = height.coerceAtLeast(1),
				scale = scale,
				offsetX = offsetX,
				offsetY = offsetY,
			),
		) { "Native GPU rig draw failed (${width}x$height)" }
	}

	/** Headless render helper for conformance tests comparing [NativeP2lrtRenderer] against `p2l_render` / Skia. */
	fun render(
		rig: P2lRuntime.Rig,
		width: Int,
		height: Int,
		scale: Float,
		offsetX: Float,
		offsetY: Float,
		quality: TargetQuality = TargetQuality.NONE,
	): Bitmap {
		val w = width.coerceAtLeast(1)
		val h = height.coerceAtLeast(1)
		val target = headlessTarget ?: device.createTarget().also { headlessTarget = it }
		checkNotNull(target.ensure(w, h, samples = quality.samples, scale = quality.scale)) {
			"Native P2LRT target $w x $h failed"
		}
		draw(rig, w, h, scale, offsetX, offsetY, target)
		val bitmap = Bitmap()
		bitmap.allocPixels(ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
		val pixmap = checkNotNull(bitmap.peekPixels()) { "Frame bitmap has no pixels" }
		try {
			val tightRowBytes = w * 4
			if (pixmap.rowBytes == tightRowBytes && pixmap.addr != 0L) {
				check(target.readPixelsToAddress(w, h, pixmap.addr)) { "Native P2LRT pixel readback failed" }
			} else {
				val bytes = checkNotNull(target.readPixels(w, h)) { "Native P2LRT pixel readback failed" }
				bitmap.installPixels(bitmap.imageInfo, bytes, tightRowBytes)
			}
		} finally {
			pixmap.close()
		}
		bitmap.notifyPixelsChanged()
		bitmap.setImmutable()
		return bitmap
	}

	override fun close() {
		headlessTarget?.close()
		headlessTarget = null
		registry.releaseAll(heldPages, defer = false)
		heldPages = emptyList()
		if (ownsRegistry) registry.close()
		pageTextureIds = IntArray(0)
	}
}
