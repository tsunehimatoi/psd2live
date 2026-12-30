package io.github.psd2live.render

import java.awt.image.BufferedImage
import java.util.IdentityHashMap

/**
 * Context-scoped reference-counted GPU texture registry shared across all renderers attached to the same
 * [GpuResources] / [WindowGpu] context (Edit Canvas, Runtime Preview Canvas, and Atlas Viewport).
 *
 * Guarantees each resident [BufferedImage] atlas page is uploaded to VRAM at most once per GPU context
 * rather than duplicated across separate renderer caches.
 */
internal class SharedPageTextureRegistry(
	private val uploadFn: (BufferedImage, Boolean, TextureFiltering) -> Int,
	private val freeFn: (Int) -> Unit,
) : AutoCloseable {
	private class Entry(val texId: Int, var refs: Int)

	private val entries = IdentityHashMap<BufferedImage, Entry>()

	val size: Int get() = entries.size

	fun acquire(image: BufferedImage, mipmaps: Boolean, filtering: TextureFiltering): Int {
		val existing = entries[image]
		if (existing != null) {
			existing.refs++
			return existing.texId
		}
		val texId = uploadFn(image, mipmaps, filtering)
		entries[image] = Entry(texId, 1)
		return texId
	}

	fun release(image: BufferedImage) {
		val entry = entries[image] ?: return
		entry.refs--
		if (entry.refs <= 0) {
			entries.remove(image)
			freeFn(entry.texId)
		}
	}

	fun releaseAll(images: Collection<BufferedImage>) {
		for (img in images) release(img)
	}

	fun clearWithoutFree() {
		entries.clear()
	}

	override fun close() {
		for (entry in entries.values) {
			freeFn(entry.texId)
		}
		entries.clear()
	}
}
