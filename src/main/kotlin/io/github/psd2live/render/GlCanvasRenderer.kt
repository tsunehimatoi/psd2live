package io.github.psd2live.render

import io.github.psd2live.document.CanvasViewport
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL14
import org.lwjgl.opengl.GL15
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GL31
import org.lwjgl.opengl.GL33
import org.lwjgl.system.MemoryUtil
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.packedAlphaModeRig
import io.github.psd2live.rig.model.packedColorModeRig
import io.github.psd2live.render.glsl.desktopCompositeShaderSources
import java.awt.image.BufferedImage
import java.util.IdentityHashMap

/**
 * Draws canvas scenes with OpenGL. Every method runs with its context current: in the app Skia's own, during a
 * [WindowGpu.turn]; in tests a headless one.
 *
 * The CPU deforms (the UI already has the geometry for picking), so the GPU only fills pixels: one VAO per mesh
 * with static UVs and indices and a dynamic position buffer, re-uploaded only when the scene hands over a
 * different array; the atlas pages as premultiplied textures; masks through the stencil buffer. The camera is a
 * uniform, so pan and zoom upload nothing.
 *
 * The texture atlas page ([AtlasScene]) goes through the same guide pass: its tiles are textured rectangles of
 * their layers' rasters, uploaded once per raster, and its wireframes line batches.
 */
internal class GlCanvasRenderer(
	/**
	 * Mipmapped atlas pages: a zoomed-out canvas samples a smaller level instead of skipping texels of the full
	 * page, which keeps edges from shimmering and the GPU's texture cache from thrashing; how they are sampled
	 * follows [GraphicsSettings] ([TextureFiltering]). Off only to compare pixel for pixel with the Skia painter,
	 * which samples the full page.
	 */
	private val mipmaps: Boolean = true,
	private val sharedTextures: SharedPageTextureRegistry? = null,
) : CanvasRenderer {
	private class Program(val id: Int) {
		private val locations = HashMap<String, Int>()
		fun uniform(name: String): Int = locations.getOrPut(name) { GL20.glGetUniformLocation(id, name) }
	}

	private class MeshBuffers(val vao: Int, val positions: Int, val uvs: Int, val indices: Int) {
		var indexCount = 0
		var positionCapacity = 0
		var positionSource: FloatArray? = null
		var uvSource: FloatArray? = null
		var indexSource: IntArray? = null
	}

	/** One canvas's framebuffer and meshes. Meshes are per view: two canvases can show two poses at once. */
	private class View {
		var framebuffer = 0
		var color = 0
		var depthStencil = 0
		var capacityWidth = 0
		var capacityHeight = 0
		val meshes = HashMap<DrawableId, MeshBuffers>()
		val usedScratch = HashSet<DrawableId>()
		val pagesScratch = ArrayList<BufferedImage>()
		/** Stencil reference of the last masked draw; cleared and restarted when it would overflow. */
		var stencilRef = 0
		/** The paint session's raster on the GPU, and the session it holds. */
		var paintTexture = 0
		var paintSession: Any? = null
		var paintWidth = 0
		var paintHeight = 0
		/** Layer rasters the atlas page draws, by array; those a frame no longer draws are freed after it. */
		val rasters = IdentityHashMap<ByteArray, Int>()
		val rastersDrawn: MutableSet<ByteArray> = java.util.Collections.newSetFromMap(IdentityHashMap())
		/** Cached overlay line/point instance VBOs keyed by FloatArray identity so pan/zoom uploads nothing. */
		val lineBuffers = IdentityHashMap<FloatArray, Int>()
		val lineBuffersDrawn: MutableSet<FloatArray> = java.util.Collections.newSetFromMap(IdentityHashMap())
		val pointBuffers = IdentityHashMap<FloatArray, Int>()
		val pointBuffersDrawn: MutableSet<FloatArray> = java.util.Collections.newSetFromMap(IdentityHashMap())
		/** The page images of the last scene drawn: their textures stay while this view may draw them again. */
		var pages: List<BufferedImage> = emptyList()
	}

	private class LayerTarget(val texture: Int, val depthStencil: Int, val framebuffer: Int) {
		fun delete() {
			GL30.glDeleteFramebuffers(framebuffer)
			GL11.glDeleteTextures(texture)
			if (depthStencil != 0) GL30.glDeleteRenderbuffers(depthStencil)
		}
	}

	/**
	 * Reusable offscreen FBO stack for non-fixed-function blends and nested [ArtworkNode.Group] subtrees,
	 * plus a destination snapshot texture and an on-demand group mask coverage texture; grow-only across views.
	 */
	private class Layers(val width: Int, val height: Int) {
		private val stack = ArrayList<LayerTarget>()
		val snapshotTexture: Int
		val snapshotFramebuffer: Int
		var maskTexture: Int = 0
			private set
		var maskFramebuffer: Int = 0
			private set

		init {
			clearGlErrors()
			var sTex = 0
			var sFb = 0
			try {
				sTex = colorTexture(width, height)
				sFb = framebuffer(sTex, 0)
				stack += createLayerTarget(width, height)
				val error = GL11.glGetError()
				check(error == GL11.GL_NO_ERROR) { "Blend layer $width x $height failed: GL error 0x${Integer.toHexString(error)}" }
			} catch (failure: Throwable) {
				stack.forEach { it.delete() }
				stack.clear()
				if (sFb != 0) GL30.glDeleteFramebuffers(sFb)
				if (sTex != 0) GL11.glDeleteTextures(sTex)
				throw failure
			}
			snapshotTexture = sTex
			snapshotFramebuffer = sFb
		}

		fun layerAt(depth: Int): LayerTarget {
			while (stack.size <= depth) {
				clearGlErrors()
				val created = createLayerTarget(width, height)
				val error = GL11.glGetError()
				if (error != GL11.GL_NO_ERROR) {
					created.delete()
					error("Blend layer depth $depth ($width x $height) failed: GL error 0x${Integer.toHexString(error)}")
				}
				stack += created
			}
			return stack[depth]
		}

		fun ensureMask(): Int {
			if (maskFramebuffer != 0) return maskFramebuffer
			clearGlErrors()
			var mTex = 0
			var mFb = 0
			try {
				mTex = colorTexture(width, height)
				mFb = framebuffer(mTex, 0)
				val error = GL11.glGetError()
				check(error == GL11.GL_NO_ERROR) { "Mask layer $width x $height failed: GL error 0x${Integer.toHexString(error)}" }
			} catch (failure: Throwable) {
				if (mFb != 0) GL30.glDeleteFramebuffers(mFb)
				if (mTex != 0) GL11.glDeleteTextures(mTex)
				throw failure
			}
			maskTexture = mTex
			maskFramebuffer = mFb
			return mFb
		}

		fun delete() {
			stack.forEach { it.delete() }
			stack.clear()
			GL30.glDeleteFramebuffers(snapshotFramebuffer)
			GL11.glDeleteTextures(snapshotTexture)
			if (maskFramebuffer != 0) GL30.glDeleteFramebuffers(maskFramebuffer)
			if (maskTexture != 0) GL11.glDeleteTextures(maskTexture)
			maskFramebuffer = 0
			maskTexture = 0
		}

		private companion object {
			fun createLayerTarget(width: Int, height: Int): LayerTarget {
				var lTex = 0
				var lDs = 0
				var lFb = 0
				try {
					lTex = colorTexture(width, height)
					lDs = GL30.glGenRenderbuffers()
					GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, lDs)
					GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH24_STENCIL8, width, height)
					GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, 0)
					lFb = framebuffer(lTex, lDs)
					return LayerTarget(lTex, lDs, lFb)
				} catch (failure: Throwable) {
					if (lFb != 0) GL30.glDeleteFramebuffers(lFb)
					if (lDs != 0) GL30.glDeleteRenderbuffers(lDs)
					if (lTex != 0) GL11.glDeleteTextures(lTex)
					throw failure
				}
			}

			fun colorTexture(width: Int, height: Int): Int = GL11.glGenTextures().also {
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, it)
				GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L)
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST)
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST)
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
			}

			fun framebuffer(texture: Int, depthStencil: Int): Int {
				val previous = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING)
				val framebuffer = GL30.glGenFramebuffers()
				GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer)
				GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texture, 0)
				if (depthStencil != 0) {
					GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_RENDERBUFFER, depthStencil)
				}
				val status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER)
				GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, previous)
				check(status == GL30.GL_FRAMEBUFFER_COMPLETE) { "Blend layer incomplete: 0x${Integer.toHexString(status)}" }
				return framebuffer
			}
		}
	}

	private val artwork = program(Shaders.ARTWORK_VERTEX, Shaders.ARTWORK_FRAGMENT).also {
		GL20.glUseProgram(it.id)
		GL20.glUniform3f(it.uniform("u_multiply"), 1f, 1f, 1f)
		GL20.glUseProgram(0)
	}
	private val composite = desktopCompositeShaderSources().let { (vertex, fragment) -> program(vertex, fragment) }
	/** The composite pass draws a triangle from `gl_VertexID` alone, but a core profile wants a vertex array bound. */
	private val emptyVao: Int = GL30.glGenVertexArrays()
	private var layers: Layers? = null
	private val lines = program(Shaders.LINE_VERTEX, Shaders.LINE_FRAGMENT)
	private val points = program(Shaders.POINT_VERTEX, Shaders.POINT_FRAGMENT)
	private val textures = IdentityHashMap<BufferedImage, Int>()
	private var pageCollectionPending = false
	private val views = HashMap<String, View>()
	private val lineVao: Int
	private val lineCorners: Int
	private val lineInstances: Int
	private val pointVao: Int
	private val pointCorners: Int
	private val pointInstances: Int
	/** Small recycle pool of overlay instance VBOs so transient drag arrays avoid glGenBuffers/glDeleteBuffers churn. */
	private val freeOverlayVbos = ArrayDeque<Int>()
	private val fillVao: Int = GL30.glGenVertexArrays()
	private val fillVertices: Int = GL15.glGenBuffers()
	/** One textured quad: positions per draw, the texture's corners fixed. */
	private val quadVao: Int = GL30.glGenVertexArrays()
	private val quadPositions: Int = GL15.glGenBuffers()
	private val quadUvs: Int = GL15.glGenBuffers()
	/** One textured quad with its own texture corners, for the atlas page's tiles. */
	private val tileVao: Int = GL30.glGenVertexArrays()
	private val tilePositions: Int = GL15.glGenBuffers()
	private val tileUvs: Int = GL15.glGenBuffers()
	private val worldUniform = FloatArray(4)
	/** The target of the scene being drawn. */
	private var target = DrawTarget(0, 1, 0)
	/** How the page and raster textures sample, following the settings. */
	private val filtering = FilteringFollower(mipmaps)

	init {
		fun quad(corners: FloatArray, instanceComponents: Int): Triple<Int, Int, Int> {
			val vao = GL30.glGenVertexArrays()
			GL30.glBindVertexArray(vao)
			val cornerBuffer = GL15.glGenBuffers()
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, cornerBuffer)
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, corners, GL15.GL_STATIC_DRAW)
			GL20.glEnableVertexAttribArray(0)
			GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, 0L)
			val instances = GL15.glGenBuffers()
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, instances)
			GL20.glEnableVertexAttribArray(1)
			GL20.glVertexAttribPointer(1, instanceComponents, GL11.GL_FLOAT, false, 0, 0L)
			GL33.glVertexAttribDivisor(1, 1)
			GL30.glBindVertexArray(0)
			return Triple(vao, cornerBuffer, instances)
		}
		quad(floatArrayOf(0f, -1f, 1f, -1f, 0f, 1f, 1f, 1f), 4).let { (vao, corners, buffer) ->
			lineVao = vao; lineCorners = corners; lineInstances = buffer
		}
		quad(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), 2).let { (vao, corners, buffer) ->
			pointVao = vao; pointCorners = corners; pointInstances = buffer
		}
		GL30.glBindVertexArray(fillVao)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, fillVertices)
		GL20.glEnableVertexAttribArray(0)
		GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, 0L)
		GL30.glBindVertexArray(quadVao)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, quadPositions)
		GL20.glEnableVertexAttribArray(0)
		GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, 0L)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, quadUvs)
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), GL15.GL_STATIC_DRAW)
		GL20.glEnableVertexAttribArray(1)
		GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 0, 0L)
		GL30.glBindVertexArray(tileVao)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, tilePositions)
		GL20.glEnableVertexAttribArray(0)
		GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, 0L)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, tileUvs)
		GL20.glEnableVertexAttribArray(1)
		GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 0, 0L)
		GL30.glBindVertexArray(0)
	}

	/**
	 * Draws [scene] for [viewId] into [target], whose first row is the frame's top: in the app a [GpuTarget] in
	 * Skia's context, which Skia then samples as it is.
	 */
	override fun draw(viewId: String, scene: GpuScene, target: DrawTarget) {
		val width = scene.width.coerceAtLeast(1)
		val height = scene.height.coerceAtLeast(1)
		val view = views.getOrPut(viewId) { View() }
		this.target = target
		filtering.follow { textures.values.asSequence() + views.values.asSequence().flatMap { it.rasters.values } }
		GL11.glViewport(0, 0, width * target.scale, height * target.scale)
		GL11.glDisable(GL11.GL_DEPTH_TEST)
		GL11.glDisable(GL11.GL_CULL_FACE)
		GL11.glDisable(GL11.GL_SCISSOR_TEST)
		GL11.glColorMask(true, true, true, true)
		GL11.glClearColor(0f, 0f, 0f, 0f)
		GL11.glClearStencil(0)
		GL11.glClear(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_STENCIL_BUFFER_BIT)
		view.stencilRef = 0
		GL11.glEnable(GL11.GL_BLEND)
		GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA)
		worldTransform(scene.viewport, width, height)
		holdPages(view, scene)

		when (scene) {
			is CanvasScene -> {
				drawArtwork(view, scene)
				drawOverlay(view, scene.overlay, width, height)
				drawPaint(view, scene.paint)
			}
			is AtlasScene -> {
				view.rastersDrawn.clear()
				drawOverlay(view, scene.overlay, width, height)
				// Rasters the page no longer shows (another page, a replaced image, the pixels hidden) give their textures back.
				if (view.rasters.size > view.rastersDrawn.size) {
					val iterator = view.rasters.entries.iterator()
					while (iterator.hasNext()) {
						val (rgba, texture) = iterator.next()
						if (rgba !in view.rastersDrawn) { GL11.glDeleteTextures(texture); iterator.remove() }
					}
				}
			}
		}

		GL30.glBindVertexArray(0)
	}

	/**
	 * Draws [scene] into [viewId]'s own framebuffer and reads it back as a premultiplied RGBA bitmap, top row first;
	 * for tests and tools on a headless context, which compare it with the software painter. The app never reads back.
	 */
	override fun render(viewId: String, scene: GpuScene): Bitmap {
		val width = scene.width.coerceAtLeast(1)
		val height = scene.height.coerceAtLeast(1)
		val view = views.getOrPut(viewId) { View() }
		ensureTarget(view, width, height)
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, view.framebuffer)
		draw(viewId, scene, DrawTarget(view.framebuffer, 1, 0))
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, view.framebuffer)
		// Straight into the bitmap's own memory: no direct buffer, no heap array, no second copy into Skia.
		val bitmap = Bitmap()
		bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
		val pixmap = checkNotNull(bitmap.peekPixels()) { "Frame bitmap has no pixels" }
		try {
			GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1)
			GL11.glPixelStorei(GL12.GL_PACK_ROW_LENGTH, pixmap.rowBytes / 4)
			GL11.nglReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixmap.addr)
			GL11.glPixelStorei(GL12.GL_PACK_ROW_LENGTH, 0)
		} finally {
			pixmap.close()
		}
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
		bitmap.notifyPixelsChanged()
		bitmap.setImmutable()
		return bitmap
	}

	/** Frees what [viewId] holds on the GPU; the next render for it starts over. */
	fun release(viewId: String) = release(viewId, handoffInFrame = false)

	override fun release(viewId: String, handoffInFrame: Boolean) {
		val view = views.remove(viewId) ?: return
		view.meshes.values.forEach(::deleteMesh)
		if (view.framebuffer != 0) GL30.glDeleteFramebuffers(view.framebuffer)
		if (view.color != 0) GL30.glDeleteRenderbuffers(view.color)
		if (view.depthStencil != 0) GL30.glDeleteRenderbuffers(view.depthStencil)
		if (view.paintTexture != 0) GL11.glDeleteTextures(view.paintTexture)
		view.rasters.values.forEach(GL11::glDeleteTextures)
		view.lineBuffers.values.forEach(GL15::glDeleteBuffers)
		view.pointBuffers.values.forEach(GL15::glDeleteBuffers)
		if (view.pages.isNotEmpty()) {
			if (handoffInFrame) pageCollectionPending = true else dropUnusedTextures()
		}
	}

	override val hasPendingPageHandoff: Boolean get() = pageCollectionPending

	/** How many atlas page textures are on the GPU. */
	override val pageTextureCount: Int get() = textures.size

	/**
	 * Makes the page images [scene] may draw, its model's atlas and the atlas page's tiles, the ones [view] holds.
	 * Every atlas rebuild makes new page images, so once no view's latest scene shows the old ones their textures,
	 * and the images they keep alive, are freed.
	 */
	private fun holdPages(view: View, scene: GpuScene) {
		val pages = view.pagesScratch
		pages.clear()
		if (scene is CanvasScene) pages.addAll(scene.rig.atlasPages)
		val overlay = when (scene) {
			is CanvasScene -> scene.overlay
			is AtlasScene -> scene.overlay
		}
		for (item in overlay.items) {
			val image = ((item as? TextureQuad)?.texture as? ImageTexture)?.image ?: continue
			var present = false
			for (i in pages.indices) {
				if (pages[i] === image) { present = true; break }
			}
			if (!present) pages += image
		}
		val changed = pages.size != view.pages.size || pages.indices.any { pages[it] !== view.pages[it] }
		if (!changed) return
		view.pages = ArrayList(pages)
		dropUnusedTextures()
	}

	/** Retire pages the frame's replacement views did not pick up. */
	override fun finishPageHandoff() {
		if (pageCollectionPending) dropUnusedTextures()
	}

	/** Deletes the page textures no view holds; two views can show two atlases at once. */
	private fun dropUnusedTextures() {
		pageCollectionPending = false
		if (textures.isEmpty()) return
		val held = java.util.Collections.newSetFromMap(IdentityHashMap<BufferedImage, Boolean>())
		for (view in views.values) held += view.pages
		val iterator = textures.entries.iterator()
		while (iterator.hasNext()) {
			val (image, texture) = iterator.next()
			if (image !in held) {
				if (sharedTextures != null) sharedTextures.release(image) else GL11.glDeleteTextures(texture)
				iterator.remove()
			}
		}
	}

	override fun close() {
		views.keys.toList().forEach(::release)
		if (sharedTextures != null) sharedTextures.releaseAll(textures.keys)
		else textures.values.forEach(GL11::glDeleteTextures)
		textures.clear()
		GL20.glDeleteProgram(artwork.id); GL20.glDeleteProgram(lines.id); GL20.glDeleteProgram(points.id)
		GL20.glDeleteProgram(composite.id); GL30.glDeleteVertexArrays(emptyVao)
		layers?.delete(); layers = null
		GL30.glDeleteVertexArrays(lineVao); GL30.glDeleteVertexArrays(pointVao); GL30.glDeleteVertexArrays(fillVao)
		GL30.glDeleteVertexArrays(quadVao); GL30.glDeleteVertexArrays(tileVao)
		GL15.glDeleteBuffers(lineCorners); GL15.glDeleteBuffers(pointCorners)
		GL15.glDeleteBuffers(lineInstances); GL15.glDeleteBuffers(pointInstances); GL15.glDeleteBuffers(fillVertices)
		GL15.glDeleteBuffers(quadPositions); GL15.glDeleteBuffers(quadUvs)
		GL15.glDeleteBuffers(tilePositions); GL15.glDeleteBuffers(tileUvs)
		freeOverlayVbos.forEach(GL15::glDeleteBuffers)
		freeOverlayVbos.clear()
	}

	private fun worldTransform(viewport: CanvasViewport, width: Int, height: Int) {
		// screen = offset + world * scale (y: offsetY - world.y * scale), then screen -> clip with the top row at
		// clip -1, which is the framebuffer's first row and so the first row glReadPixels returns.
		worldUniform[0] = (2.0 * viewport.scale / width).toFloat()
		worldUniform[1] = (2.0 * viewport.offsetX / width - 1.0).toFloat()
		worldUniform[2] = (-2.0 * viewport.scale / height).toFloat()
		worldUniform[3] = (2.0 * viewport.offsetY / height - 1.0).toFloat()
	}

	private fun drawArtwork(view: View, scene: CanvasScene) {
		val drawables = scene.rig.drawablesById
		val pages = scene.rig.atlasPages
		GL20.glUseProgram(artwork.id)
		GL20.glUniform4fv(artwork.uniform("u_world"), worldUniform)
		GL20.glUniform1i(artwork.uniform("u_texture"), 0)
		GL13.glActiveTexture(GL13.GL_TEXTURE0)
		val solid = artwork.uniform("u_solid")
		val opacity = artwork.uniform("u_opacity")
		val multiply = artwork.uniform("u_multiply")
		val screen = artwork.uniform("u_screen")
		val used = view.usedScratch
		used.clear()
		fun meshFor(id: DrawableId): MeshBuffers? {
			val drawable = drawables[id] ?: return null
			val mesh = drawable.mesh ?: return null
			val world = scene.geometry.worldPositions[id] ?: return null
			used += id
			return syncMesh(view, id, world, mesh.uvs, mesh.indices)
		}
		/**
		 * The part, its masks and its hover wash into the bound framebuffer, whose stencil holds nothing below [ref];
		 * [multisampled] when that is the frame's own multisampled target, not a blend layer.
		 */
		fun drawPart(draw: ArtworkDraw, buffers: MeshBuffers, page: BufferedImage, ref: Int, multisampled: Boolean, applyStencilMask: Boolean = true) {
			val masked = applyStencilMask && draw.maskIds.isNotEmpty()
			if (masked) {
				// The stencil receives the mask without color. The part tests equality, or inequality for an inverted mask.
				GL11.glEnable(GL11.GL_STENCIL_TEST)
				GL11.glColorMask(false, false, false, false)
				GL11.glStencilFunc(GL11.GL_ALWAYS, ref, 0xff)
				GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_REPLACE)
				// Multisampled, a mask texel covers as many of a pixel's samples as it is opaque (alpha to coverage):
				// the mask's edge antialiases instead of cutting at half.
				val coverage = multisampled
				if (coverage) GL11.glEnable(GL13.GL_SAMPLE_ALPHA_TO_COVERAGE)
				GL20.glUniform4f(solid, 0f, 0f, 0f, if (coverage) MASK_COVERAGE else MASK_WRITE)
				draw.maskIds.forEachIndexed { index, maskId ->
					val mask = meshFor(maskId) ?: return@forEachIndexed
					val maskPage = pages.getOrNull(draw.maskPages.getOrElse(index) { draw.page }) ?: return@forEachIndexed
					GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture(maskPage))
					drawMesh(mask)
				}
				if (coverage) GL11.glDisable(GL13.GL_SAMPLE_ALPHA_TO_COVERAGE)
				GL11.glColorMask(true, true, true, true)
				GL11.glStencilFunc(if (draw.invertMask) GL11.GL_NOTEQUAL else GL11.GL_EQUAL, ref, 0xff)
				GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP)
			}
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture(page))
			GL20.glUniform4f(solid, 0f, 0f, 0f, -1f)
			GL20.glUniform1f(opacity, draw.opacity)
			GL20.glUniform3f(multiply, draw.multiply.red, draw.multiply.green, draw.multiply.blue)
			GL20.glUniform3f(screen, draw.screen.red, draw.screen.green, draw.screen.blue)
			when (draw.blendMode) {
				// Cubism's pre-5.3 add and multiply, which leave the alpha under them as it is.
				BlendMode.AdditivePremultiplied -> GL14.glBlendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE)
				BlendMode.MultiplyPremultiplied ->
					GL14.glBlendFuncSeparate(GL11.GL_DST_COLOR, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE)
				else -> {}
			}
			drawMesh(buffers)
			GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA)
			if (draw.tintColor != 0) {
				val a = draw.tintAlpha.coerceIn(0f, 1f)
				val c = draw.tintColor
				GL20.glUniform4f(solid, (c ushr 16 and 0xff) / 255f * a, (c ushr 8 and 0xff) / 255f * a, (c and 0xff) / 255f * a, a)
				drawMesh(buffers)
			}
			if (masked) GL11.glDisable(GL11.GL_STENCIL_TEST)
		}
		val fbWidth = scene.width * this.target.scale
		val fbHeight = scene.height * this.target.scale

		fun applyScissor(region: IntArray?) {
			if (region == null) {
				GL11.glDisable(GL11.GL_SCISSOR_TEST)
			} else {
				GL11.glEnable(GL11.GL_SCISSOR_TEST)
				GL11.glScissor(region[0], region[1], region[2], region[3])
			}
		}

		fun unionRegion(a: IntArray?, b: IntArray?): IntArray? {
			if (a == null) return b
			if (b == null) return a
			val x0 = minOf(a[0], b[0])
			val y0 = minOf(a[1], b[1])
			val x1 = maxOf(a[0] + a[2], b[0] + b[2])
			val y1 = maxOf(a[1] + a[3], b[1] + b[3])
			return intArrayOf(x0, y0, x1 - x0, y1 - y0)
		}

		fun intersectRegion(a: IntArray?, b: IntArray?): IntArray? {
			if (a == null) return b
			if (b == null) return a
			val x0 = maxOf(a[0], b[0])
			val y0 = maxOf(a[1], b[1])
			val x1 = minOf(a[0] + a[2], b[0] + b[2])
			val y1 = minOf(a[1] + a[3], b[1] + b[3])
			return if (x1 <= x0 || y1 <= y0) null else intArrayOf(x0, y0, x1 - x0, y1 - y0)
		}

		fun nodeRegion(node: ArtworkNode): IntArray? = when (node) {
			is ArtworkNode.Leaf -> scene.geometry.worldPositions[node.draw.drawableId]?.let { screenRegion(it, fbWidth, fbHeight) }
			is ArtworkNode.Group -> {
				var acc: IntArray? = null
				for (child in node.children) acc = unionRegion(acc, nodeRegion(child))
				acc
			}
		}

		fun compositeToTarget(
			currentFbo: Int,
			layerTexture: Int,
			maskTexture: Int,
			invertMask: Boolean,
			region: IntArray,
			colorMode: Int,
			alphaMode: Int,
			layerOpacity: Float,
			multR: Float,
			multG: Float,
			multB: Float,
			scrR: Float,
			scrG: Float,
			scrB: Float,
			layers: Layers,
			activeScissor: IntArray?,
		) {
			applyScissor(region)
			GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, currentFbo)
			GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, layers.snapshotFramebuffer)
			val x1 = region[0] + region[2]
			val y1 = region[1] + region[3]
			GL30.glBlitFramebuffer(region[0], region[1], x1, y1, region[0], region[1], x1, y1, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST)
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, currentFbo)
			GL11.glDisable(GL11.GL_BLEND)
			GL20.glUseProgram(composite.id)
			GL20.glUniform2f(composite.uniform("screenTexSize"), layers.width.toFloat(), layers.height.toFloat())
			GL20.glUniform1i(composite.uniform("colorMode"), colorMode)
			GL20.glUniform1i(composite.uniform("alphaMode"), alphaMode)
			GL20.glUniform1f(composite.uniform("opacity"), layerOpacity)
			GL20.glUniform3f(composite.uniform("multiplyColor"), multR, multG, multB)
			GL20.glUniform3f(composite.uniform("screenColor"), scrR, scrG, scrB)
			val masked = maskTexture != 0
			GL20.glUniform1i(composite.uniform("useMask"), if (masked) 1 else 0)
			GL20.glUniform1i(composite.uniform("invertMask"), if (masked && invertMask) 1 else 0)
			GL20.glUniform1i(composite.uniform("layerTexture"), 1)
			GL20.glUniform1i(composite.uniform("destTexture"), 2)
			GL20.glUniform1i(composite.uniform("maskTexture"), 3)
			GL13.glActiveTexture(GL13.GL_TEXTURE1)
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, layerTexture)
			GL13.glActiveTexture(GL13.GL_TEXTURE2)
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, layers.snapshotTexture)
			if (masked) {
				GL13.glActiveTexture(GL13.GL_TEXTURE3)
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, maskTexture)
			}
			GL30.glBindVertexArray(emptyVao)
			GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3)
			if (masked) {
				GL13.glActiveTexture(GL13.GL_TEXTURE3)
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
			}
			GL13.glActiveTexture(GL13.GL_TEXTURE2)
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
			GL13.glActiveTexture(GL13.GL_TEXTURE1)
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
			GL13.glActiveTexture(GL13.GL_TEXTURE0)
			applyScissor(activeScissor)
			GL11.glEnable(GL11.GL_BLEND)
			GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA)
			GL20.glUseProgram(artwork.id)
		}

		fun renderMaskCoverage(
			maskIds: List<DrawableId>,
			maskPages: IntArray,
			fallbackPage: Int,
			region: IntArray,
			layers: Layers,
		): Int {
			if (maskIds.isEmpty()) return 0
			val maskFbo = layers.ensureMask()
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, maskFbo)
			applyScissor(region)
			GL11.glClear(GL11.GL_COLOR_BUFFER_BIT)
			GL11.glEnable(GL11.GL_BLEND)
			GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA)
			GL20.glUseProgram(artwork.id)
			GL13.glActiveTexture(GL13.GL_TEXTURE0)
			GL20.glUniform4f(solid, 0f, 0f, 0f, MASK_COVERAGE)
			maskIds.forEachIndexed { index, maskId ->
				val mask = meshFor(maskId) ?: return@forEachIndexed
				if (mask.indexCount == 0) return@forEachIndexed
				val maskPage = pages.getOrNull(maskPages.getOrElse(index) { fallbackPage }) ?: return@forEachIndexed
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture(maskPage))
				drawMesh(mask)
			}
			return layers.maskTexture
		}

		fun drawSingle(
			draw: ArtworkDraw,
			currentFbo: Int,
			stencilRef: IntArray,
			multisampled: Boolean,
			activeScissor: IntArray?,
			depth: Int,
		) {
			val buffers = meshFor(draw.drawableId) ?: return
			if (buffers.indexCount == 0) return
			val page = pages.getOrNull(draw.page) ?: return
			if (draw.fixedFunction) {
				var ref = 0
				if (draw.maskIds.isNotEmpty()) {
					if (stencilRef[0] == 255) {
						GL11.glClear(GL11.GL_STENCIL_BUFFER_BIT)
						stencilRef[0] = 0
					}
					ref = ++stencilRef[0]
				}
				drawPart(draw, buffers, page, ref, multisampled)
			} else {
				val world = scene.geometry.worldPositions[draw.drawableId] ?: return
				val region = intersectRegion(screenRegion(world, fbWidth, fbHeight), activeScissor) ?: return
				val layers = ensureLayers(fbWidth, fbHeight)
				val leafLayer = layers.layerAt(depth)
				GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, leafLayer.framebuffer)
				applyScissor(region)
				GL11.glClear(GL11.GL_COLOR_BUFFER_BIT)
				drawPart(draw, buffers, page, 0, multisampled = false, applyStencilMask = false)
				val resolvedMaskTexture = renderMaskCoverage(draw.maskIds, draw.maskPages, draw.page, region, layers)
				compositeToTarget(
					currentFbo = currentFbo,
					layerTexture = leafLayer.texture,
					maskTexture = resolvedMaskTexture,
					invertMask = draw.invertMask,
					region = region,
					colorMode = packedColorModeRig(draw.blendMode),
					alphaMode = packedAlphaModeRig(draw.alphaBlend),
					layerOpacity = 1f,
					multR = 1f,
					multG = 1f,
					multB = 1f,
					scrR = 0f,
					scrG = 0f,
					scrB = 0f,
					layers = layers,
					activeScissor = activeScissor,
				)
			}
		}

		fun drawNodes(
			nodes: List<ArtworkNode>,
			currentFbo: Int,
			stencilRef: IntArray,
			multisampled: Boolean,
			activeScissor: IntArray?,
			depth: Int,
		) {
			for (node in nodes) when (node) {
				is ArtworkNode.Leaf -> drawSingle(node.draw, currentFbo, stencilRef, multisampled, activeScissor, depth)
				is ArtworkNode.Group -> {
					if (node.opacity <= 0.001f || node.children.isEmpty()) continue
					if (node.drawsInPlace) {
						drawNodes(node.children, currentFbo, stencilRef, multisampled, activeScissor, depth)
						continue
					}
					val region = intersectRegion(nodeRegion(node), activeScissor) ?: continue
					val layers = ensureLayers(fbWidth, fbHeight)
					val groupLayer = layers.layerAt(depth)
					GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, groupLayer.framebuffer)
					applyScissor(region)
					GL11.glClear(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_STENCIL_BUFFER_BIT)
					val childStencil = intArrayOf(0)
					drawNodes(node.children, groupLayer.framebuffer, childStencil, multisampled = false, activeScissor = region, depth = depth + 1)
					val resolvedMaskTexture = renderMaskCoverage(node.maskIds, node.maskPages, 0, region, layers)
					compositeToTarget(
						currentFbo = currentFbo,
						layerTexture = groupLayer.texture,
						maskTexture = resolvedMaskTexture,
						invertMask = node.invertMask,
						region = region,
						colorMode = packedColorModeRig(node.blendMode),
						alphaMode = packedAlphaModeRig(node.alphaBlend),
						layerOpacity = node.opacity,
						multR = node.multiply.red,
						multG = node.multiply.green,
						multB = node.multiply.blue,
						scrR = node.screen.red,
						scrG = node.screen.green,
						scrB = node.screen.blue,
						layers = layers,
						activeScissor = activeScissor,
					)
				}
			}
		}

		val rootStencil = intArrayOf(view.stencilRef)
		if (scene.nodes.isNotEmpty()) {
			drawNodes(scene.nodes, this.target.framebuffer, rootStencil, target.samples > 1, activeScissor = null, depth = 0)
		} else {
			for (draw in scene.draws) {
				drawSingle(draw, this.target.framebuffer, rootStencil, target.samples > 1, activeScissor = null, depth = 0)
			}
		}
		view.stencilRef = rootStencil[0]
		applyScissor(null)
		// The paint draft and textured quads share the program and draw untinted.
		GL20.glUniform3f(multiply, 1f, 1f, 1f)
		GL20.glUniform3f(screen, 0f, 0f, 0f)
		GL30.glBindVertexArray(0)
		// Meshes that left the scene (deleted, hidden for good) give their buffers back.
		if (view.meshes.size > used.size) {
			val gone = view.meshes.keys.filter { it !in used }
			for (id in gone) view.meshes.remove(id)?.let(::deleteMesh)
		}
	}

	private fun ensureLayers(width: Int, height: Int): Layers {
		val current = layers
		if (current != null && width <= current.width && height <= current.height) return current
		current?.delete()
		return Layers(maxOf(width, current?.width ?: 0), maxOf(height, current?.height ?: 0)).also { layers = it }
	}

	/** The framebuffer pixels (x, y from the bottom, width, height) [world]'s points cover, padded; null off the frame. */
	private fun screenRegion(world: FloatArray, width: Int, height: Int): IntArray? {
		var left = Float.POSITIVE_INFINITY; var right = Float.NEGATIVE_INFINITY
		var bottom = Float.POSITIVE_INFINITY; var top = Float.NEGATIVE_INFINITY
		for (i in 0 until world.size - 1 step 2) {
			val x = ((worldUniform[0] * world[i] + worldUniform[1]) * 0.5f + 0.5f) * width
			val y = ((worldUniform[2] * world[i + 1] + worldUniform[3]) * 0.5f + 0.5f) * height
			left = minOf(left, x); right = maxOf(right, x); bottom = minOf(bottom, y); top = maxOf(top, y)
		}
		val x0 = (kotlin.math.floor(left).toInt() - 2).coerceAtLeast(0)
		val y0 = (kotlin.math.floor(bottom).toInt() - 2).coerceAtLeast(0)
		val x1 = (kotlin.math.ceil(right).toInt() + 2).coerceAtMost(width)
		val y1 = (kotlin.math.ceil(top).toInt() + 2).coerceAtMost(height)
		return if (x1 <= x0 || y1 <= y0) null else intArrayOf(x0, y0, x1 - x0, y1 - y0)
	}

	private fun drawMesh(buffers: MeshBuffers) {
		GL30.glBindVertexArray(buffers.vao)
		GL11.glDrawElements(GL11.GL_TRIANGLES, buffers.indexCount, GL11.GL_UNSIGNED_INT, 0L)
	}

	private fun drawOverlay(view: View, overlay: OverlayScene, width: Int, height: Int) {
		view.lineBuffersDrawn.clear()
		view.pointBuffersDrawn.clear()
		if (overlay.items.isEmpty()) {
			pruneOverlayBuffers(view.lineBuffers, view.lineBuffersDrawn)
			pruneOverlayBuffers(view.pointBuffers, view.pointBuffersDrawn)
			return
		}
		// The artwork's masks leave their references behind; the fills count from a clean stencil.
		GL11.glClear(GL11.GL_STENCIL_BUFFER_BIT)
		for (item in overlay.items) when (item) {
			is PolylineBatch -> drawPolyline(item, width, height)
			is LineBatch -> {
				if (item.segments.size < 4) continue
				GL20.glUseProgram(lines.id)
				GL20.glUniform1f(lines.uniform("u_once"), 0f)
				GL20.glUniform4fv(lines.uniform("u_world"), worldUniform)
				GL20.glUniform2f(lines.uniform("u_viewport"), width.toFloat(), height.toFloat())
				GL30.glBindVertexArray(lineVao)
				val vbo = cachedOverlayVbo(view.lineBuffers, view.lineBuffersDrawn, item.segments)
				GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo)
				GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, 0, 0L)
				GL20.glUniform1f(lines.uniform("u_width"), item.width)
				setColor(lines.uniform("u_color"), item.argb)
				GL31.glDrawArraysInstanced(GL11.GL_TRIANGLE_STRIP, 0, 4, item.segments.size / 4)
			}
			is PointBatch -> {
				if (item.centers.size < 2) continue
				GL20.glUseProgram(points.id)
				GL20.glUniform1f(points.uniform("u_once"), 0f)
				GL20.glUniform4fv(points.uniform("u_world"), worldUniform)
				GL20.glUniform2f(points.uniform("u_viewport"), width.toFloat(), height.toFloat())
				GL30.glBindVertexArray(pointVao)
				val vbo = cachedOverlayVbo(view.pointBuffers, view.pointBuffersDrawn, item.centers)
				GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo)
				GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 0, 0L)
				GL20.glUniform1f(points.uniform("u_radius"), item.radius)
				GL20.glUniform1f(points.uniform("u_ring"), item.ring)
				setColor(points.uniform("u_fill"), item.fillArgb)
				setColor(points.uniform("u_stroke"), item.strokeArgb)
				GL31.glDrawArraysInstanced(GL11.GL_TRIANGLE_STRIP, 0, 4, item.centers.size / 2)
			}
			is FillBatch -> drawFill(item)
			is TextureQuad -> drawQuad(view, item)
		}
		pruneOverlayBuffers(view.lineBuffers, view.lineBuffersDrawn)
		pruneOverlayBuffers(view.pointBuffers, view.pointBuffersDrawn)
		GL30.glBindVertexArray(0)
	}

	/** Returns the VBO holding [data], uploading once per array identity so pan/zoom skips glBufferData. */
	private fun cachedOverlayVbo(
		cache: IdentityHashMap<FloatArray, Int>,
		drawn: MutableSet<FloatArray>,
		data: FloatArray,
	): Int {
		drawn += data
		return cache.getOrPut(data) {
			val vbo = freeOverlayVbos.removeFirstOrNull() ?: GL15.glGenBuffers()
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo)
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, data, GL15.GL_STREAM_DRAW)
			vbo
		}
	}

	private fun pruneOverlayBuffers(cache: IdentityHashMap<FloatArray, Int>, drawn: Set<FloatArray>) {
		if (cache.size <= drawn.size) return
		val iterator = cache.entries.iterator()
		while (iterator.hasNext()) {
			val (array, vbo) = iterator.next()
			if (array !in drawn) {
				iterator.remove()
				if (freeOverlayVbos.size < MAX_POOLED_OVERLAY_VBOS) freeOverlayVbos.addLast(vbo)
				else GL15.glDeleteBuffers(vbo)
			}
		}
	}

	/**
	 * The paint session's raster: its changed areas written into the view's texture, then the texture drawn as
	 * one quad over the document, where document pixel (x, y) is world (x, -y). Above the guides, as the
	 * software canvas draws its tiles.
	 */
	private fun drawPaint(view: View, paint: PaintScene?) {
		if (paint == null) {
			if (view.paintTexture != 0) { GL11.glDeleteTextures(view.paintTexture); view.paintTexture = 0 }
			view.paintSession = null
			return
		}
		if (view.paintTexture == 0 || view.paintSession !== paint.session ||
			view.paintWidth != paint.width || view.paintHeight != paint.height) {
			if (view.paintTexture == 0) view.paintTexture = GL11.glGenTextures()
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, view.paintTexture)
			clearGlErrors()
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, paint.width, paint.height, 0, GL11.GL_RGBA,
				GL11.GL_UNSIGNED_BYTE, null as java.nio.ByteBuffer?)
			val texture = view.paintTexture
			view.paintTexture = 0
			checkTextureUpload(texture, paint.width, paint.height)
			view.paintTexture = texture
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
			view.paintSession = paint.session
			view.paintWidth = paint.width
			view.paintHeight = paint.height
		}
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, view.paintTexture)
		GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1)
		for (upload in paint.uploads) {
			if (upload.width <= 0 || upload.height <= 0 || upload.x < 0 || upload.y < 0 ||
				upload.x + upload.width > paint.width || upload.y + upload.height > paint.height) continue
			val pixels = MemoryUtil.memAlloc(upload.rgba.size)
			try {
				pixels.put(upload.rgba).flip()
				GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, upload.x, upload.y, upload.width, upload.height,
					GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels)
			} finally {
				MemoryUtil.memFree(pixels)
			}
		}
		// Document (x, y) is world (x, -y).
		val c = paint.corners
		GL20.glUseProgram(artwork.id)
		GL20.glUniform4fv(artwork.uniform("u_world"), worldUniform)
		GL20.glUniform1i(artwork.uniform("u_texture"), 0)
		GL20.glUniform1f(artwork.uniform("u_opacity"), 1f)
		GL20.glUniform4f(artwork.uniform("u_solid"), 0f, 0f, 0f, -1f)
		GL13.glActiveTexture(GL13.GL_TEXTURE0)
		GL30.glBindVertexArray(quadVao)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, quadPositions)
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, floatArrayOf(c[0], -c[1], c[2], -c[3], c[4], -c[5], c[6], -c[7]), GL15.GL_STREAM_DRAW)
		GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4)
		GL30.glBindVertexArray(0)
	}

	/**
	 * A textured rectangle, inside its clip rectangles when it has them: they are written to the stencil first and
	 * the texels drawn only where it is set.
	 */
	private fun drawQuad(view: View, quad: TextureQuad) {
		val texture = when (val source = quad.texture) {
			is ImageTexture -> texture(source.image)
			is RasterTexture -> rasterTexture(view, source) ?: return
		}
		val clip = quad.clip
		if (clip != null) {
			if (clip.size < 4) return
			val vertices = FloatArray(clip.size / 4 * 12)
			for (r in 0 until clip.size / 4) {
				val x0 = clip[r * 4]; val y0 = clip[r * 4 + 1]; val x1 = clip[r * 4 + 2]; val y1 = clip[r * 4 + 3]
				floatArrayOf(x0, y0, x1, y0, x0, y1, x1, y0, x1, y1, x0, y1).copyInto(vertices, r * 12)
			}
			GL20.glUseProgram(artwork.id)
			GL20.glUniform4fv(artwork.uniform("u_world"), worldUniform)
			GL20.glUniform4f(artwork.uniform("u_solid"), 0f, 0f, 0f, 1f)
			GL30.glBindVertexArray(fillVao)
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, fillVertices)
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, vertices, GL15.GL_STREAM_DRAW)
			GL11.glClear(GL11.GL_STENCIL_BUFFER_BIT)
			GL11.glEnable(GL11.GL_STENCIL_TEST)
			GL11.glColorMask(false, false, false, false)
			GL11.glStencilFunc(GL11.GL_ALWAYS, 1, 0xff)
			GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_REPLACE)
			GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, vertices.size / 2)
			GL11.glColorMask(true, true, true, true)
			GL11.glStencilFunc(GL11.GL_EQUAL, 1, 0xff)
			GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP)
		}
		GL20.glUseProgram(artwork.id)
		GL20.glUniform4fv(artwork.uniform("u_world"), worldUniform)
		GL20.glUniform1i(artwork.uniform("u_texture"), 0)
		GL20.glUniform1f(artwork.uniform("u_opacity"), quad.alpha)
		GL20.glUniform4f(artwork.uniform("u_solid"), 0f, 0f, 0f, -1f)
		GL13.glActiveTexture(GL13.GL_TEXTURE0)
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture)
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, if (quad.nearest) GL11.GL_NEAREST else GL11.GL_LINEAR)
		GL30.glBindVertexArray(tileVao)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, tilePositions)
		// A strip of top left, top right, bottom left, bottom right; a turned quad gives its own corners.
		val c = quad.corners
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, if (c != null) floatArrayOf(c[0], c[1], c[2], c[3], c[6], c[7], c[4], c[5])
			else floatArrayOf(quad.x0, quad.y0, quad.x1, quad.y0, quad.x0, quad.y1, quad.x1, quad.y1), GL15.GL_STREAM_DRAW)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, tileUvs)
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, floatArrayOf(quad.u0, quad.v0, quad.u1, quad.v0, quad.u0, quad.v1, quad.u1, quad.v1), GL15.GL_STREAM_DRAW)
		GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4)
		if (clip != null) GL11.glDisable(GL11.GL_STENCIL_TEST)
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
	}

	/** [raster] as a premultiplied, mipmapped texture of [view], uploaded once per pixel array; null when it is empty. */
	private fun rasterTexture(view: View, raster: RasterTexture): Int? {
		val width = raster.width
		val height = raster.height
		if (width <= 0 || height <= 0 || raster.rgba.size < width * height * 4) return null
		view.rastersDrawn += raster.rgba
		return view.rasters.getOrPut(raster.rgba) {
			val pixels = MemoryUtil.memAlloc(width * height * 4)
			try {
				PageTextures.premultiplyRgbaInto(raster.rgba, width * height, pixels)
				// Absolute writes leave the buffer at position 0 with its full limit, as GL expects.
				pixels.position(0)
				val texture = GL11.glGenTextures()
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture)
				GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1)
				clearGlErrors()
				GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels)
				if (mipmaps) GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D)
				checkTextureUpload(texture, width, height)
				PageTextures.applyFiltering(filtering.current, mipmaps)
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
				texture
			} finally {
				MemoryUtil.memFree(pixels)
			}
		}
	}

	/**
	 * The segments, then a disc at every vertex for the round joins and caps, all under one stencil rule: a pixel
	 * is painted by the first piece that covers it at least half and by none after.
	 */
	private fun drawPolyline(batch: PolylineBatch, width: Int, height: Int) {
		val n = batch.points.size / 2
		if (n < 2) return
		val count = if (batch.closed) n else n - 1
		val segments = FloatArray(count * 4)
		for (i in 0 until count) {
			val j = (i + 1) % n
			segments[i * 4] = batch.points[i * 2]; segments[i * 4 + 1] = batch.points[i * 2 + 1]
			segments[i * 4 + 2] = batch.points[j * 2]; segments[i * 4 + 3] = batch.points[j * 2 + 1]
		}
		GL11.glClear(GL11.GL_STENCIL_BUFFER_BIT)
		GL11.glEnable(GL11.GL_STENCIL_TEST)
		GL11.glStencilFunc(GL11.GL_EQUAL, 0, 0xff)
		GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_INCR)
		GL20.glUseProgram(lines.id)
		GL20.glUniform1f(lines.uniform("u_once"), 1f)
		GL20.glUniform4fv(lines.uniform("u_world"), worldUniform)
		GL20.glUniform2f(lines.uniform("u_viewport"), width.toFloat(), height.toFloat())
		GL20.glUniform1f(lines.uniform("u_width"), batch.width)
		setColor(lines.uniform("u_color"), batch.argb)
		GL30.glBindVertexArray(lineVao)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, lineInstances)
		GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, 0, 0L)
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, segments, GL15.GL_STREAM_DRAW)
		GL31.glDrawArraysInstanced(GL11.GL_TRIANGLE_STRIP, 0, 4, count)
		GL20.glUseProgram(points.id)
		GL20.glUniform1f(points.uniform("u_once"), 1f)
		GL20.glUniform4fv(points.uniform("u_world"), worldUniform)
		GL20.glUniform2f(points.uniform("u_viewport"), width.toFloat(), height.toFloat())
		GL20.glUniform1f(points.uniform("u_radius"), batch.width * 0.5f)
		GL20.glUniform1f(points.uniform("u_ring"), 0f)
		setColor(points.uniform("u_fill"), batch.argb)
		setColor(points.uniform("u_stroke"), batch.argb)
		GL30.glBindVertexArray(pointVao)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, pointInstances)
		GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 0, 0L)
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, batch.points, GL15.GL_STREAM_DRAW)
		GL31.glDrawArraysInstanced(GL11.GL_TRIANGLE_STRIP, 0, 4, n)
		GL11.glDisable(GL11.GL_STENCIL_TEST)
	}

	/**
	 * Stencil, then cover: each outline's triangle fan inverts the stencil, which leaves exactly the even-odd
	 * interior set, and one quad over the outlines' bounds paints it and clears the stencil behind itself.
	 */
	private fun drawFill(batch: FillBatch) {
		val contours = batch.contours.filter { it.size >= 6 }
		if (contours.isEmpty()) return
		val total = contours.sumOf { it.size }
		val vertices = FloatArray(total + 12)
		var n = 0
		var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
		for (contour in contours) {
			contour.copyInto(vertices, n)
			n += contour.size
			for (i in contour.indices step 2) {
				minX = minOf(minX, contour[i]); maxX = maxOf(maxX, contour[i])
				minY = minOf(minY, contour[i + 1]); maxY = maxOf(maxY, contour[i + 1])
			}
		}
		floatArrayOf(minX, minY, maxX, minY, minX, maxY, maxX, minY, maxX, maxY, minX, maxY).copyInto(vertices, n)
		GL20.glUseProgram(artwork.id)
		GL20.glUniform4fv(artwork.uniform("u_world"), worldUniform)
		GL30.glBindVertexArray(fillVao)
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, fillVertices)
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, vertices, GL15.GL_STREAM_DRAW)
		GL11.glEnable(GL11.GL_STENCIL_TEST)
		GL11.glColorMask(false, false, false, false)
		GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 0xff)
		GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_INVERT)
		var first = 0
		for (contour in contours) {
			GL11.glDrawArrays(GL11.GL_TRIANGLE_FAN, first, contour.size / 2)
			first += contour.size / 2
		}
		GL11.glColorMask(true, true, true, true)
		GL11.glStencilFunc(GL11.GL_NOTEQUAL, 0, 0xff)
		GL11.glStencilOp(GL11.GL_ZERO, GL11.GL_ZERO, GL11.GL_ZERO)
		setColor(artwork.uniform("u_solid"), batch.argb)
		GL11.glDrawArrays(GL11.GL_TRIANGLES, first, 6)
		GL11.glDisable(GL11.GL_STENCIL_TEST)
	}

	/** Premultiplied from unpremultiplied ARGB. */
	private fun setColor(location: Int, argb: Int) {
		val a = (argb ushr 24 and 0xff) / 255f
		GL20.glUniform4f(location, (argb ushr 16 and 0xff) / 255f * a, (argb ushr 8 and 0xff) / 255f * a, (argb and 0xff) / 255f * a, a)
	}

	private fun syncMesh(view: View, id: DrawableId, world: FloatArray, uvs: FloatArray, indices: IntArray): MeshBuffers {
		val buffers = view.meshes.getOrPut(id) {
			val vao = GL30.glGenVertexArrays()
			MeshBuffers(vao, GL15.glGenBuffers(), GL15.glGenBuffers(), GL15.glGenBuffers()).also { created ->
				GL30.glBindVertexArray(vao)
				GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, created.positions)
				GL20.glEnableVertexAttribArray(0)
				GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, 0L)
				GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, created.uvs)
				GL20.glEnableVertexAttribArray(1)
				GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 0, 0L)
				GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, created.indices)
				GL30.glBindVertexArray(0)
			}
		}
		// Identity, not contents: the editor's copy-on-write keeps an untouched mesh's arrays the same instances.
		if (buffers.positionSource !== world) {
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, buffers.positions)
			if (world.size > buffers.positionCapacity) {
				GL15.glBufferData(GL15.GL_ARRAY_BUFFER, world, GL15.GL_DYNAMIC_DRAW)
				buffers.positionCapacity = world.size
			} else GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, world)
			buffers.positionSource = world
		}
		if (buffers.uvSource !== uvs) {
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, buffers.uvs)
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, uvs, GL15.GL_STATIC_DRAW)
			buffers.uvSource = uvs
		}
		if (buffers.indexSource !== indices) {
			// Indices past the vertex count would read outside the buffers; such a mesh draws nothing.
			val vertexCount = minOf(world.size, uvs.size) / 2
			val valid = indices.size % 3 == 0 && indices.all { it in 0 until vertexCount }
			GL30.glBindVertexArray(buffers.vao)
			GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, buffers.indices)
			GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, if (valid) indices else IntArray(0), GL15.GL_STATIC_DRAW)
			GL30.glBindVertexArray(0)
			buffers.indexCount = if (valid) indices.size else 0
			buffers.indexSource = indices
		}
		return buffers
	}

	private fun deleteMesh(buffers: MeshBuffers) {
		GL30.glDeleteVertexArrays(buffers.vao)
		GL15.glDeleteBuffers(buffers.positions)
		GL15.glDeleteBuffers(buffers.uvs)
		GL15.glDeleteBuffers(buffers.indices)
	}

	/** [image] as a premultiplied texture ([PageTextures.upload]), uploaded once per page instance. */
	private fun texture(image: BufferedImage): Int = textures.getOrPut(image) {
		sharedTextures?.acquire(image, mipmaps, filtering.current) ?: PageTextures.upload(image, mipmaps, filtering.current)
	}

	private fun ensureTarget(view: View, width: Int, height: Int) {
		if (view.framebuffer != 0 && width <= view.capacityWidth && height <= view.capacityHeight) return
		// Grow-only: a dock drag resizes every frame, and reallocating each time would stall on every step.
		val capacityWidth = maxOf(width, view.capacityWidth)
		val capacityHeight = maxOf(height, view.capacityHeight)
		if (view.framebuffer == 0) view.framebuffer = GL30.glGenFramebuffers()
		if (view.color != 0) GL30.glDeleteRenderbuffers(view.color)
		if (view.depthStencil != 0) GL30.glDeleteRenderbuffers(view.depthStencil)
		view.color = GL30.glGenRenderbuffers()
		GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, view.color)
		GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL11.GL_RGBA8, capacityWidth, capacityHeight)
		view.depthStencil = GL30.glGenRenderbuffers()
		GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, view.depthStencil)
		GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH24_STENCIL8, capacityWidth, capacityHeight)
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, view.framebuffer)
		GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL30.GL_RENDERBUFFER, view.color)
		GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_RENDERBUFFER, view.depthStencil)
		val status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER)
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
		check(status == GL30.GL_FRAMEBUFFER_COMPLETE) { "Canvas framebuffer incomplete: 0x${Integer.toHexString(status)}" }
		view.capacityWidth = capacityWidth
		view.capacityHeight = capacityHeight
	}

	private fun program(vertex: String, fragment: String): Program {
		fun compile(type: Int, source: String): Int {
			val shader = GL20.glCreateShader(type)
			GL20.glShaderSource(shader, source)
			GL20.glCompileShader(shader)
			if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) != GL11.GL_TRUE) {
				val log = GL20.glGetShaderInfoLog(shader)
				GL20.glDeleteShader(shader)
				error("Shader compile failed: $log")
			}
			return shader
		}
		val vs = compile(GL20.GL_VERTEX_SHADER, vertex)
		val fs = try {
			compile(GL20.GL_FRAGMENT_SHADER, fragment)
		} catch (failure: Throwable) {
			GL20.glDeleteShader(vs)
			throw failure
		}
		val id = GL20.glCreateProgram()
		GL20.glAttachShader(id, vs)
		GL20.glAttachShader(id, fs)
		GL20.glLinkProgram(id)
		GL20.glDetachShader(id, vs)
		GL20.glDetachShader(id, fs)
		GL20.glDeleteShader(vs)
		GL20.glDeleteShader(fs)
		if (GL20.glGetProgrami(id, GL20.GL_LINK_STATUS) != GL11.GL_TRUE) {
			val log = GL20.glGetProgramInfoLog(id)
			GL20.glDeleteProgram(id)
			error("Program link failed: $log")
		}
		return Program(id)
	}

	private companion object {
		/** `u_solid.a` that makes the artwork program write a mask: texels at least half opaque, no colour. */
		const val MASK_WRITE = -2f
		/** As [MASK_WRITE], with alpha to coverage: every texel not transparent, its alpha choosing the samples. */
		const val MASK_COVERAGE = -3f
		const val MAX_POOLED_OVERLAY_VBOS = 32
	}
}
