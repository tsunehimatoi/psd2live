package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.awt.image.BufferedImage
import java.util.IdentityHashMap

/**
 * Native GPU renderer for evaluated [P2lRuntime.Rig] instances (`.p2lrt` and `cubism-host` `.moc3` previews)
 * over `p2l_gpu_draw_rig` (ABI 1.7: macOS Metal, Windows Direct3D 12, and cross-platform reference software).
 *
 * Unlike [P2lrtGlRenderer], dynamic deformed vertices never cross the JVM FFM boundary: `p2l_gpu_draw_rig`
 * reads `P2lRig`'s evaluated geometry, render commands, isolated part composites, dynamic surfaces (`SURF`),
 * and 18×5 blend/alpha modes directly inside `p2l_runtime` and records commands onto the shared native queue.
 */
internal class NativeP2lrtRenderer(
	private val device: P2lRuntime.GpuDevice,
	private val sharedTextures: SharedPageTextureRegistry? = null,
	private val activeTargetProvider: () -> P2lRuntime.GpuDevice.GpuTarget? = { null },
) : AutoCloseable {
	private val textures = IdentityHashMap<BufferedImage, Int>()
	private var pageTextureIds: IntArray = IntArray(0)
	private val filtering = NativeFilteringFollower(mipmaps = true)
	private var headlessTarget: P2lRuntime.GpuDevice.GpuTarget? = null

	fun setRig(rig: P2lRuntime.Rig, pages: List<BufferedImage>) {
		val kept = java.util.Collections.newSetFromMap(IdentityHashMap<BufferedImage, Boolean>()).apply {
			addAll(pages)
		}
		val iterator = textures.entries.iterator()
		while (iterator.hasNext()) {
			val (image, texId) = iterator.next()
			if (image !in kept) {
				if (sharedTextures != null) sharedTextures.release(image) else device.freeTexture(texId)
				iterator.remove()
			}
		}
		pageTextureIds = IntArray(pages.size) { index ->
			val page = pages[index]
			textures.getOrPut(page) {
				sharedTextures?.acquire(page, mipmaps = true, filtering = filtering.current)
					?: NativePageTextures.upload(device, page, mipmaps = true, filtering = filtering.current)
			}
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
		filtering.follow(device) { textures.values.asSequence() }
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
		if (sharedTextures != null) sharedTextures.releaseAll(textures.keys)
		else textures.values.forEach(device::freeTexture)
		textures.clear()
		pageTextureIds = IntArray(0)
	}
}
