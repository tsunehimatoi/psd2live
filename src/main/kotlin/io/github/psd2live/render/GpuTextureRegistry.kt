/** Context-scoped reference-counted GPU texture registry shared across a window's renderers. */
package io.github.psd2live.render

import java.awt.image.BufferedImage
import java.util.IdentityHashMap

/**
 * Context-scoped reference-counted GPU texture registry shared across all renderers attached to the same
 * [GpuResources] / [WindowGpu] context (Edit Canvas, Runtime Preview Canvas, and Atlas Viewport).
 *
 * Guarantees each resident [BufferedImage] atlas page is uploaded to VRAM at most once per GPU context
 * rather than duplicated across separate renderer caches, and centralizes in-frame page handoff so a view
 * replacement in the same frame reuses resident pages without re-uploading.
 */
internal class SharedPageTextureRegistry(
	private val uploadFn: (BufferedImage, Boolean, TextureFiltering) -> Int,
	private val freeFn: (Int) -> Unit,
) : AutoCloseable {
	private class Entry(val texId: Int, var refs: Int)

	private val entries = IdentityHashMap<BufferedImage, Entry>()
	private val deferredFrees = IdentityHashMap<BufferedImage, Entry>()

	val size: Int get() = entries.size + deferredFrees.size

	val hasPendingDeferred: Boolean get() = deferredFrees.isNotEmpty()

	fun textureIds(): Sequence<Int> =
		entries.values.asSequence().map { it.texId } + deferredFrees.values.asSequence().map { it.texId }

	fun lookup(image: BufferedImage): Int =
		entries[image]?.texId ?: deferredFrees[image]?.texId ?: 0

	fun acquire(image: BufferedImage, mipmaps: Boolean, filtering: TextureFiltering): Int {
		entries[image]?.let { existing ->
			existing.refs++
			return existing.texId
		}
		deferredFrees.remove(image)?.let { revived ->
			revived.refs = 1
			entries[image] = revived
			return revived.texId
		}
		val texId = uploadFn(image, mipmaps, filtering)
		entries[image] = Entry(texId, 1)
		return texId
	}

	fun release(image: BufferedImage, defer: Boolean = false) {
		val entry = entries[image] ?: return
		entry.refs--
		if (entry.refs <= 0) {
			entries.remove(image)
			if (defer) {
				entry.refs = 0
				deferredFrees[image] = entry
			} else {
				freeFn(entry.texId)
			}
		}
	}

	fun releaseAll(images: Collection<BufferedImage>, defer: Boolean = false) {
		for (img in images) release(img, defer = defer)
	}

	fun flushDeferred() {
		if (deferredFrees.isEmpty()) return
		for (entry in deferredFrees.values) {
			freeFn(entry.texId)
		}
		deferredFrees.clear()
	}

	fun clearWithoutFree() {
		entries.clear()
		deferredFrees.clear()
	}

	override fun close() {
		for (entry in entries.values) {
			freeFn(entry.texId)
		}
		for (entry in deferredFrees.values) {
			freeFn(entry.texId)
		}
		entries.clear()
		deferredFrees.clear()
	}
}
