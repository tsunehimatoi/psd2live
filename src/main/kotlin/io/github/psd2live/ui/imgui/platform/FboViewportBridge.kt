package io.github.psd2live.ui.imgui.platform

import imgui.ImGui
import org.lwjgl.opengl.GL30C
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Offscreen OpenGL FBO + RGBA8 color texture bridge for embedding live 3D/2D canvas viewports into
 * Dear ImGui windows via zero-copy `ImGui.image(...)` calls.
 *
 * Static viewports stay clean between edits so their FBO texture is reused across frames without
 * re-rendering; animated or resized viewports mark themselves dirty via [markDirty] or [resizeIfNeeded].
 */
class FboViewportBridge(
	val id: String,
	private val withDepthStencil: Boolean = true,
) : AutoCloseable {

	var fboId: Int = 0
		private set
	var colorTextureId: Int = 0
		private set
	var depthStencilRboId: Int = 0
		private set
	var widthPx: Int = 0
		private set
	var heightPx: Int = 0
		private set

	private var dirty: Boolean = true
	private val prevViewport = IntArray(4)
	private var prevFbo: Int = 0

	val isAllocated: Boolean
		get() = fboId != 0 && colorTextureId != 0 && widthPx > 0 && heightPx > 0

	val isDirty: Boolean
		get() = dirty || !isAllocated

	/** Requests a redraw of this FBO on the next render pass. */
	fun markDirty() {
		dirty = true
	}

	/** Clears the dirty flag once rendering to the FBO completes. */
	fun clearDirty() {
		dirty = false
	}

	/**
	 * Ensures the underlying OpenGL FBO and color texture match [targetWidthPx] x [targetHeightPx].
	 * Returns true if storage was created or resized (and automatically marks the viewport dirty).
	 */
	fun resizeIfNeeded(targetWidthPx: Int, targetHeightPx: Int): Boolean {
		val w = max(1, targetWidthPx)
		val h = max(1, targetHeightPx)
		if (isAllocated && w == widthPx && h == heightPx) return false
		allocate(w, h)
		widthPx = w
		heightPx = h
		dirty = true
		return true
	}

	private fun allocate(w: Int, h: Int) {
		releaseGlObjects()
		val prevDrawFbo = GL30C.glGetInteger(GL30C.GL_FRAMEBUFFER_BINDING)

		fboId = GL30C.glGenFramebuffers()
		GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fboId)

		colorTextureId = GL30C.glGenTextures()
		GL30C.glBindTexture(GL30C.GL_TEXTURE_2D, colorTextureId)
		GL30C.glTexImage2D(
			GL30C.GL_TEXTURE_2D,
			0,
			GL30C.GL_RGBA8,
			w,
			h,
			0,
			GL30C.GL_RGBA,
			GL30C.GL_UNSIGNED_BYTE,
			null as ByteBuffer?,
		)
		GL30C.glTexParameteri(GL30C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_MIN_FILTER, GL30C.GL_LINEAR)
		GL30C.glTexParameteri(GL30C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_MAG_FILTER, GL30C.GL_LINEAR)
		GL30C.glTexParameteri(GL30C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_WRAP_S, GL30C.GL_CLAMP_TO_EDGE)
		GL30C.glTexParameteri(GL30C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_WRAP_T, GL30C.GL_CLAMP_TO_EDGE)
		GL30C.glFramebufferTexture2D(
			GL30C.GL_FRAMEBUFFER,
			GL30C.GL_COLOR_ATTACHMENT0,
			GL30C.GL_TEXTURE_2D,
			colorTextureId,
			0,
		)

		if (withDepthStencil) {
			depthStencilRboId = GL30C.glGenRenderbuffers()
			GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, depthStencilRboId)
			GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, GL30C.GL_DEPTH24_STENCIL8, w, h)
			GL30C.glFramebufferRenderbuffer(
				GL30C.GL_FRAMEBUFFER,
				GL30C.GL_DEPTH_STENCIL_ATTACHMENT,
				GL30C.GL_RENDERBUFFER,
				depthStencilRboId,
			)
		}

		val status = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER)
		GL30C.glBindTexture(GL30C.GL_TEXTURE_2D, 0)
		GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, 0)
		GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, prevDrawFbo)
		check(status == GL30C.GL_FRAMEBUFFER_COMPLETE) {
			"Incomplete viewport FBO '$id' ($w x $h): GL status=0x${status.toString(16)}"
		}
	}

	/** Binds this FBO and sets `glViewport(0, 0, widthPx, heightPx)`, saving prior bindings for [unbind]. */
	fun bind() {
		check(isAllocated) { "FboViewportBridge '$id' must be sized before bind()" }
		prevFbo = GL30C.glGetInteger(GL30C.GL_FRAMEBUFFER_BINDING)
		GL30C.glGetIntegerv(GL30C.GL_VIEWPORT, prevViewport)
		GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fboId)
		GL30C.glViewport(0, 0, widthPx, heightPx)
	}

	/** Restores the FBO and viewport active prior to [bind], and marks the surface clean. */
	fun unbind(markClean: Boolean = true) {
		GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, prevFbo)
		GL30C.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
		if (markClean) dirty = false
	}

	/** Convenience scoped render helper that skips execution unless dirty or [force] is true. */
	inline fun renderIfNeeded(
		targetWidthPx: Int,
		targetHeightPx: Int,
		force: Boolean = false,
		block: (widthPx: Int, heightPx: Int) -> Unit,
	): Boolean {
		resizeIfNeeded(targetWidthPx, targetHeightPx)
		if (!force && !isDirty) return false
		bind()
		try {
			block(widthPx, heightPx)
		} finally {
			unbind(markClean = true)
		}
		return true
	}

	/** Draws the FBO color texture into the active ImGui window using OpenGL bottom-up UV flip. */
	fun drawImGuiImage(displayWidth: Float, displayHeight: Float) {
		if (!isAllocated || displayWidth <= 0f || displayHeight <= 0f) return
		ImGui.image(colorTextureId.toLong(), displayWidth, displayHeight, 0f, 1f, 1f, 0f)
	}

	private fun releaseGlObjects() {
		if (depthStencilRboId != 0) {
			GL30C.glDeleteRenderbuffers(depthStencilRboId)
			depthStencilRboId = 0
		}
		if (colorTextureId != 0) {
			GL30C.glDeleteTextures(colorTextureId)
			colorTextureId = 0
		}
		if (fboId != 0) {
			GL30C.glDeleteFramebuffers(fboId)
			fboId = 0
		}
	}

	override fun close() {
		releaseGlObjects()
		widthPx = 0
		heightPx = 0
		dirty = true
	}
}

/**
 * Registry of named offscreen FBO bridges (`canvas`, `canvas:<uuid>`, etc.) owned by the host GL context.
 */
class ViewportFboRegistry : AutoCloseable {
	private val bridges = LinkedHashMap<String, FboViewportBridge>()

	fun getOrCreate(id: String, withDepthStencil: Boolean = true): FboViewportBridge =
		bridges.getOrPut(id) { FboViewportBridge(id, withDepthStencil) }

	fun get(id: String): FboViewportBridge? = bridges[id]

	fun markAllDirty() {
		for (bridge in bridges.values) bridge.markDirty()
	}

	fun retainOnly(activeIds: Set<String>) {
		val iterator = bridges.entries.iterator()
		while (iterator.hasNext()) {
			val entry = iterator.next()
			if (entry.key !in activeIds) {
				entry.value.close()
				iterator.remove()
			}
		}
	}

	fun ids(): Set<String> = bridges.keys.toSet()

	override fun close() {
		for (bridge in bridges.values) bridge.close()
		bridges.clear()
	}
}
