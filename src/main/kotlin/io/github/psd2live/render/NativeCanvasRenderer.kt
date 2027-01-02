/**
 * Unified native GPU canvas and atlas-page renderer combining `p2l_gpu` artwork drawing with vector overlays.
 */
package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.packedAlphaModeRig
import io.github.psd2live.rig.model.packedColorModeRig
import io.github.psd2live.util.runQuietly
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.awt.image.BufferedImage
import java.nio.ByteOrder
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

internal object NativePageTextures {
	fun TextureFiltering.toNativeFilter(mipmaps: Boolean): Int {
		if (!mipmaps || !this.mipmaps) return P2lRuntime.GPU_FILTER_BILINEAR
		return when (this.anisotropy) {
			4 -> P2lRuntime.GPU_FILTER_ANISO_4X
			8 -> P2lRuntime.GPU_FILTER_ANISO_8X
			16 -> P2lRuntime.GPU_FILTER_ANISO_16X
			else -> P2lRuntime.GPU_FILTER_TRILINEAR
		}
	}

	fun upload(
		device: P2lRuntime.GpuDevice,
		image: BufferedImage,
		mipmaps: Boolean,
		filtering: TextureFiltering,
	): Int {
		val width = image.width
		val height = image.height
		val pixelCount = width * height
		val filterCode = filtering.toNativeFilter(mipmaps)
		val littleEndian = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
		val intData = PageTextures.wholeIntRaster(image, pixelCount)
		val id = when {
			littleEndian && intData != null && image.type == BufferedImage.TYPE_INT_ARGB_PRE ->
				device.uploadTexture(
					intData,
					width,
					height,
					format = P2lRuntime.GPU_PIXEL_BGRA8_PREMUL,
					mipmaps = mipmaps,
					filtering = filterCode,
				)
			littleEndian ->
				device.uploadTextureFromIntWriter(
					width = width,
					height = height,
					format = P2lRuntime.GPU_PIXEL_BGRA8_PREMUL,
					mipmaps = mipmaps,
					filtering = filterCode,
				) { outBuf ->
					PageTextures.writePremultipliedArgbInto(image, intData, pixelCount, outBuf)
				}
			else -> {
				val premul = PageTextures.toPremultipliedArgb(image)
				val rgba = ByteArray(pixelCount * 4)
				for (i in 0 until pixelCount) {
					val c = premul[i]
					val o = i * 4
					rgba[o] = (c ushr 16).toByte()
					rgba[o + 1] = (c ushr 8).toByte()
					rgba[o + 2] = c.toByte()
					rgba[o + 3] = (c ushr 24).toByte()
				}
				device.uploadTexture(
					rgba,
					width,
					height,
					format = P2lRuntime.GPU_PIXEL_RGBA8_PREMUL,
					mipmaps = mipmaps,
					filtering = filterCode,
				)
			}
		}
		if (id == 0) {
			error("Texture $width x $height upload failed: out of memory")
		}
		return id
	}
}

internal class NativeFilteringFollower(private val mipmaps: Boolean) {
	var current: TextureFiltering = wanted()
		private set

	private fun wanted(): TextureFiltering =
		if (mipmaps) GraphicsSettings.current.textureFiltering else TextureFiltering.BILINEAR

	fun follow(device: P2lRuntime.GpuDevice, textures: () -> Sequence<Int>) {
		val next = wanted()
		if (next == current) return
		current = next
		val filterCode = with(NativePageTextures) { next.toNativeFilter(mipmaps) }
		for (textureId in textures()) {
			device.setTextureFiltering(textureId, filterCode)
		}
	}
}

/**
 * Unified GPU editing-canvas and atlas-page renderer combining pure `p2l_gpu_draw_canvas_scene` (Artwork,
 * `TextureQuad`, and incremental [PaintScene] uploads) with standalone `psd2live_desktop_host` zero-copy vector
 * overlay drawing (`LineBatch`, `PointBatch`, `PolylineBatch`, `FillBatch`) across Direct3D 12, Metal,
 * OpenGL 3.3, and the cross-platform reference software backend.
 *
 * Keeps copy-on-write mesh identity caching (pan/zoom uploads zero vertices; deformation uploads only changed
 * world-position arrays), incremental [PaintScene] sub-rectangle updates, atlas page handoff across multi-window
 * transitions, 18×5 blend/alpha composite layers, and smooth mask coverage unions with zero CPU readback.
 */
internal class NativeCanvasRenderer(
	private val device: P2lRuntime.GpuDevice,
	private val mipmaps: Boolean = true,
	private val sharedTextures: SharedPageTextureRegistry? = null,
	private val overlayRenderer: DesktopHostNative.OverlayRenderer? = null,
) : AutoCloseable {
	private class CachedMesh(val id: Int) {
		var validIndices: Boolean = false
		var lastVertexCount: Int = -1
		var positionSource: FloatArray? = null
		var uvSource: FloatArray? = null
		var indexSource: IntArray? = null
	}

	private class View {
		var headlessTarget: P2lRuntime.GpuDevice.GpuTarget? = null
		val meshes = HashMap<DrawableId, CachedMesh>()
		val usedScratch = HashSet<DrawableId>()
		val pagesScratch = ArrayList<BufferedImage>()
		var paintTexture: Int = 0
		var paintSession: Any? = null
		var paintWidth: Int = 0
		var paintHeight: Int = 0
		val rasters = IdentityHashMap<ByteArray, Int>()
		val rastersDrawn: MutableSet<ByteArray> = java.util.Collections.newSetFromMap(IdentityHashMap())
		var pages: List<BufferedImage> = emptyList()
	}

	private val nextMeshId = AtomicInteger(1)
	private val encoder = P2lRuntime.GpuSceneEncoder(initialWords = 8192)
	private val overlayEncoder = DesktopOverlayEncoder(initialWords = 4096)
	private val ownsRegistry = sharedTextures == null
	private val registry = sharedTextures ?: SharedPageTextureRegistry(
		uploadFn = { img, mip, filt -> NativePageTextures.upload(device, img, mip, filt) },
		freeFn = device::freeTexture,
	)
	private val views = HashMap<String, View>()
	private val filtering = NativeFilteringFollower(mipmaps)
	private var leafMaskMeshes = IntArray(8)
	private var leafMaskTextures = IntArray(8)

	val hasPendingPageHandoff: Boolean get() = registry.hasPendingDeferred

	val pageTextureCount: Int get() = registry.size

	internal fun rasterTextureCountForTest(viewId: String): Int = views[viewId]?.rasters?.size ?: 0

	fun draw(viewId: String, scene: GpuScene, target: DrawTarget) {
		val nativeTarget = checkNotNull(target.nativeTarget) {
			"NativeCanvasRenderer requires a DrawTarget backed by P2lRuntime.GpuDevice.GpuTarget"
		}
		val width = scene.width.coerceAtLeast(1)
		val height = scene.height.coerceAtLeast(1)
		val view = views.getOrPut(viewId) { View() }
		filtering.follow(device) {
			registry.textureIds() + views.values.asSequence().flatMap { it.rasters.values }
		}
		holdPages(view, scene)
		encoder.reset()
		overlayEncoder.reset()
		target.softwareOverlayPostProcess = null

		view.rastersDrawn.clear()
		when (scene) {
			is CanvasScene -> {
				encodeArtwork(view, scene)
				encodePaint(view, scene.paint)
				encodeOverlay(view, scene.overlay)
			}
			is AtlasScene -> {
				encodeOverlay(view, scene.overlay)
			}
		}
		sweepUnusedRasters(view.rasters, view.rastersDrawn, device::freeTexture)

		val sx = scene.viewport.scale.toFloat()
		val tx = scene.viewport.offsetX.toFloat()
		val sy = (-scene.viewport.scale).toFloat()
		val ty = scene.viewport.offsetY.toFloat()
		// Always run `drawCanvasScene` (even with 0 words for vector-only AtlasScene) so `p2l_runtime`
		// clears the target to transparent before `desktop-host` blends overlays with LoadOp=Load.
		check(device.drawCanvasScene(nativeTarget, width, height, sx, tx, sy, ty, encoder)) {
			"Native GPU canvas scene draw failed (${width}x$height)"
		}
		if (overlayEncoder.wordCount > 0) {
			if (device.backend == P2lRuntime.GPU_BACKEND_SOFTWARE) {
				target.softwareOverlayPostProcess = { rgbaAddress, rgbaBytes, w, h ->
					val host = DesktopHostNative.load()
						?: error("PSD2Live desktop-host native library is required for software overlay rendering")
					val ok = if (rgbaAddress != 0L) {
						host.drawSoftwareToAddress(rgbaAddress, w, h, sx, tx, sy, ty, overlayEncoder)
					} else {
						host.drawSoftware(checkNotNull(rgbaBytes), w, h, sx, tx, sy, ty, overlayEncoder)
					}
					check(ok) { "Software desktop overlay draw failed (${w}x$h)" }
				}
			} else {
				val overlay = checkNotNull(overlayRenderer) {
					"DesktopHostNative.OverlayRenderer is required to draw vector overlays on GPU backend ${device.backend}"
				}
				val info = checkNotNull(target.nativeTargetInfo) {
					"NativeCanvasRenderer requires DrawTarget.nativeTargetInfo to draw hardware vector overlays"
				}
				val nativeHandle = if (device.backend == P2lRuntime.GPU_BACKEND_OPENGL) {
					val fb = if (target.framebuffer != 0) target.framebuffer else nativeTarget.glFramebuffer()
					check(fb != 0) { "OpenGL native target has no resolve framebuffer" }
					fb.toLong() and 0xFFFFFFFFL
				} else {
					info.nativeTexture
				}
				check(
					overlay.draw(
						nativeTargetHandle = nativeHandle,
						targetCapacityW = info.capacityWidth,
						targetCapacityH = info.capacityHeight,
						nativeFormat = info.nativeFormat,
						logicalW = width,
						logicalH = height,
						sx = sx, tx = tx, sy = sy, ty = ty,
						encoder = overlayEncoder,
					),
				) { "Native GPU desktop overlay draw failed (${width}x$height)" }
			}
		}
	}

	fun render(viewId: String, scene: GpuScene): Bitmap {
		val width = scene.width.coerceAtLeast(1)
		val height = scene.height.coerceAtLeast(1)
		val view = views.getOrPut(viewId) { View() }
		val target = view.headlessTarget ?: device.createTarget().also { view.headlessTarget = it }
		val info = checkNotNull(target.ensure(width, height, samples = 0, scale = 1)) {
			"Render target $width x $height failed: out of memory"
		}
		val glFb = if (device.backend == P2lRuntime.GPU_BACKEND_OPENGL) target.glFramebuffer() else 0
		val drawTarget = DrawTarget(glFb, 1, 0, target, info)
		draw(viewId, scene, drawTarget)

		val bitmap = Bitmap()
		bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
		val pixmap = checkNotNull(bitmap.peekPixels()) { "Frame bitmap has no pixels" }
		try {
			val tightRowBytes = width * 4
			if (pixmap.rowBytes == tightRowBytes && pixmap.addr != 0L) {
				check(target.readPixelsToAddress(width, height, pixmap.addr)) {
					"Native GPU target pixel readback failed"
				}
				drawTarget.softwareOverlayPostProcess?.invoke(pixmap.addr, null, width, height)
			} else {
				val bytes = checkNotNull(target.readPixels(width, height)) {
					"Native GPU target pixel readback failed"
				}
				drawTarget.softwareOverlayPostProcess?.invoke(0L, bytes, width, height)
				bitmap.installPixels(bitmap.imageInfo, bytes, tightRowBytes)
			}
		} finally {
			pixmap.close()
		}
		bitmap.notifyPixelsChanged()
		bitmap.setImmutable()
		return bitmap
	}

	fun release(viewId: String, handoffInFrame: Boolean = false) {
		val view = views.remove(viewId) ?: return
		view.meshes.values.forEach { device.freeMesh(it.id) }
		view.meshes.clear()
		view.headlessTarget?.close()
		view.headlessTarget = null
		if (view.paintTexture != 0) {
			device.freeTexture(view.paintTexture)
			view.paintTexture = 0
		}
		view.paintSession = null
		view.rasters.values.forEach(device::freeTexture)
		view.rasters.clear()
		view.rastersDrawn.clear()
		if (view.pages.isNotEmpty()) {
			registry.releaseAll(view.pages, defer = handoffInFrame)
			view.pages = emptyList()
		}
	}

	fun finishPageHandoff() {
		registry.flushDeferred()
	}

	override fun close() {
		views.keys.toList().forEach { release(it, handoffInFrame = false) }
		if (ownsRegistry) registry.close() else registry.flushDeferred()
		encoder.close()
		overlayEncoder.close()
	}

	private fun holdPages(view: View, scene: GpuScene) {
		val pages = view.pagesScratch
		pages.clear()
		if (scene is CanvasScene) {
			for (img in scene.rig.atlasPages) {
				var present = false
				for (i in pages.indices) {
					if (pages[i] === img) { present = true; break }
				}
				if (!present) pages += img
			}
		}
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
		val prev = view.pages
		val changed = pages.size != prev.size || pages.indices.any { pages[it] !== prev[it] }
		if (!changed) return
		acquireAndReleasePages(registry, prev, pages, mipmaps, filtering.current)
		view.pages = ArrayList(pages)
	}

	companion object {
		internal fun acquireAndReleasePages(
			registry: SharedPageTextureRegistry,
			prev: List<BufferedImage>,
			next: List<BufferedImage>,
			mipmaps: Boolean,
			filtering: TextureFiltering,
		) {
			val acquired = ArrayList<BufferedImage>()
			try {
				for (img in next) {
					if (prev.none { it === img }) {
						registry.acquire(img, mipmaps, filtering)
						acquired.add(img)
					}
				}
			} catch (failure: Throwable) {
				for (i in acquired.lastIndex downTo 0) {
					runQuietly { registry.release(acquired[i], defer = false) }
				}
				throw failure
			}
			for (img in prev) {
				if (next.none { it === img }) {
					registry.release(img, defer = false)
				}
			}
		}

		internal fun sweepUnusedRasters(
			rasters: IdentityHashMap<ByteArray, Int>,
			rastersDrawn: Set<ByteArray>,
			freeTexture: (Int) -> Unit,
		) {
			if (rasters.size <= rastersDrawn.size) return
			val iterator = rasters.entries.iterator()
			while (iterator.hasNext()) {
				val (rgba, texId) = iterator.next()
				if (rgba !in rastersDrawn) {
					freeTexture(texId)
					iterator.remove()
				}
			}
		}
	}

	private fun texture(image: BufferedImage): Int {
		val existing = registry.lookup(image)
		return if (existing != 0) existing else registry.acquire(image, mipmaps, filtering.current)
	}

	private fun syncMesh(
		view: View,
		id: DrawableId,
		world: FloatArray,
		uvs: FloatArray,
		indices: IntArray,
	): CachedMesh {
		val mesh = view.meshes.getOrPut(id) { CachedMesh(nextMeshId.getAndIncrement()) }
		val posChanged = mesh.positionSource !== world
		val uvChanged = mesh.uvSource !== uvs
		val idxChanged = mesh.indexSource !== indices
		if (posChanged || uvChanged || idxChanged) {
			val vertexCount = minOf(world.size, uvs.size) / 2
			if (idxChanged || vertexCount != mesh.lastVertexCount) {
				mesh.validIndices = indices.size >= 3 && indices.size % 3 == 0 && indices.all { it in 0 until vertexCount }
				mesh.lastVertexCount = vertexCount
			}
			val uploadIndices = if (idxChanged) {
				if (mesh.validIndices) indices else IntArray(0)
			} else if (!mesh.validIndices) {
				IntArray(0)
			} else null
			check(
				device.syncMesh(
					mesh.id,
					if (posChanged) world else null,
					if (uvChanged) uvs else null,
					uploadIndices,
				),
			) { "Native GPU mesh sync failed for ${id.raw}" }
			mesh.positionSource = world
			mesh.uvSource = uvs
			mesh.indexSource = indices
		}
		return mesh
	}

	private fun encodeArtwork(view: View, scene: CanvasScene) {
		val drawables = scene.rig.drawablesById
		val pages = scene.rig.atlasPages
		val used = view.usedScratch
		used.clear()

		fun meshFor(id: DrawableId, world: FloatArray?): CachedMesh? {
			val drawable = drawables[id] ?: return null
			val mesh = drawable.mesh ?: return null
			if (world == null) return null
			used += id
			return syncMesh(view, id, world, mesh.uvs, mesh.indices)
		}

		fun encodeLeaf(draw: ArtworkDraw) {
			val mesh = meshFor(draw.drawableId, scene.geometry.worldPositions[draw.drawableId]) ?: return
			if (!mesh.validIndices) return
			val page = pages.getOrNull(draw.page) ?: return
			val texId = texture(page)

			var mCount = 0
			if (draw.maskIds.isNotEmpty()) {
				if (leafMaskMeshes.size < draw.maskIds.size) {
					leafMaskMeshes = IntArray(draw.maskIds.size)
					leafMaskTextures = IntArray(draw.maskIds.size)
				}
				draw.maskIds.forEachIndexed { idx, maskId ->
					val maskMesh = meshFor(maskId, scene.geometry.maskPositions(maskId)) ?: return@forEachIndexed
					if (!maskMesh.validIndices) return@forEachIndexed
					val maskPage = pages.getOrNull(draw.maskPages.getOrElse(idx) { draw.page }) ?: return@forEachIndexed
					leafMaskMeshes[mCount] = maskMesh.id
					leafMaskTextures[mCount] = texture(maskPage)
					mCount++
				}
				// Masks with nothing to draw cover nothing, and a scene without masks would show the mesh whole.
				if (mCount == 0 && !draw.invertMask) return
			}

			val hasTint = draw.tintColor != 0
			val flags = (if (mCount > 0 && draw.invertMask) P2lRuntime.GPU_LEAF_INVERT_MASK else 0) or
				(if (hasTint) P2lRuntime.GPU_LEAF_HAS_TINT else 0)
			var tintR = 0f
			var tintG = 0f
			var tintB = 0f
			var tintA = 0f
			if (hasTint) {
				val a = draw.tintAlpha.coerceIn(0f, 1f)
				val c = draw.tintColor
				tintR = (c ushr 16 and 0xff) / 255f * a
				tintG = (c ushr 8 and 0xff) / 255f * a
				tintB = (c and 0xff) / 255f * a
				tintA = a
			}

			encoder.drawLeaf(
				meshId = mesh.id,
				textureId = texId,
				blendMode = packedColorModeRig(draw.blendMode),
				alphaMode = packedAlphaModeRig(draw.alphaBlend),
				flags = flags,
				opacity = draw.opacity,
				multR = draw.multiply.red,
				multG = draw.multiply.green,
				multB = draw.multiply.blue,
				scrR = draw.screen.red,
				scrG = draw.screen.green,
				scrB = draw.screen.blue,
				tintR = tintR,
				tintG = tintG,
				tintB = tintB,
				tintA = tintA,
				maskMeshIds = if (mCount > 0) leafMaskMeshes else null,
				maskTextureIds = if (mCount > 0) leafMaskTextures else null,
				maskCount = mCount,
			)
		}

		fun encodeNodes(nodes: List<ArtworkNode>) {
			for (node in nodes) when (node) {
				is ArtworkNode.Leaf -> encodeLeaf(node.draw)
				is ArtworkNode.Group -> {
					if (node.opacity <= 0.001f || node.children.isEmpty()) continue
					if (node.drawsInPlace) {
						encodeNodes(node.children)
						continue
					}
					var mCount = 0
					var groupMaskMeshes: IntArray? = null
					var groupMaskTextures: IntArray? = null
					if (node.maskIds.isNotEmpty()) {
						groupMaskMeshes = IntArray(node.maskIds.size)
						groupMaskTextures = IntArray(node.maskIds.size)
						node.maskIds.forEachIndexed { idx, maskId ->
							val maskMesh = meshFor(maskId, scene.geometry.maskPositions(maskId)) ?: return@forEachIndexed
							if (!maskMesh.validIndices) return@forEachIndexed
							val maskPage = pages.getOrNull(node.maskPages.getOrElse(idx) { 0 }) ?: return@forEachIndexed
							groupMaskMeshes[mCount] = maskMesh.id
							groupMaskTextures[mCount] = texture(maskPage)
							mCount++
						}
						if (mCount == 0 && !node.invertMask) continue
					}
					val flags = if (mCount > 0 && node.invertMask) P2lRuntime.GPU_GROUP_INVERT_MASK else 0
					encoder.beginGroup(
						blendMode = packedColorModeRig(node.blendMode),
						alphaMode = packedAlphaModeRig(node.alphaBlend),
						flags = flags,
						opacity = node.opacity,
						multR = node.multiply.red,
						multG = node.multiply.green,
						multB = node.multiply.blue,
						scrR = node.screen.red,
						scrG = node.screen.green,
						scrB = node.screen.blue,
						maskMeshIds = groupMaskMeshes,
						maskTextureIds = groupMaskTextures,
						maskCount = mCount,
					)
					encodeNodes(node.children)
					encoder.endGroup()
				}
			}
		}

		if (scene.nodes.isNotEmpty()) {
			encodeNodes(scene.nodes)
		} else {
			for (draw in scene.draws) encodeLeaf(draw)
		}

		if (view.meshes.size > used.size) {
			val gone = view.meshes.keys.filter { it !in used }
			for (id in gone) view.meshes.remove(id)?.let { device.freeMesh(it.id) }
		}
	}

	private fun encodeOverlay(view: View, overlay: OverlayScene) {
		if (overlay.items.isEmpty()) return
		for (item in overlay.items) when (item) {
			is LineBatch -> {
				if (item.segments.size >= 4) {
					overlayEncoder.lineBatch(item.argb, item.width, item.segments)
				}
			}
			is PointBatch -> {
				if (item.centers.size >= 2) {
					overlayEncoder.pointBatch(item.fillArgb, item.strokeArgb, item.radius, item.ring, item.centers)
				}
			}
			is PolylineBatch -> {
				if (item.points.size >= 4) {
					overlayEncoder.polylineBatch(item.argb, item.width, item.closed, item.points)
				}
			}
			is FillBatch -> {
				if (item.contours.isNotEmpty()) {
					overlayEncoder.fillBatch(item.argb, item.contours)
				}
			}
			is TextureQuad -> encodeQuad(view, item)
		}
	}

	private fun encodeQuad(view: View, quad: TextureQuad) {
		val clip = quad.clip
		if (clip != null && clip.size < 4) return
		val texId = when (val source = quad.texture) {
			is ImageTexture -> texture(source.image)
			is RasterTexture -> rasterTexture(view, source) ?: return
		}
		val c = quad.corners
		if (c != null && c.size >= 8) {
			encoder.textureQuad(
				textureId = texId,
				nearest = quad.nearest,
				alpha = quad.alpha,
				c0x = c[0], c0y = c[1],
				c1x = c[2], c1y = c[3],
				c2x = c[6], c2y = c[7],
				c3x = c[4], c3y = c[5],
				u0 = quad.u0, v0 = quad.v0,
				u1 = quad.u1, v1 = quad.v1,
				clipRects = clip,
			)
		} else {
			encoder.textureQuad(
				textureId = texId,
				nearest = quad.nearest,
				alpha = quad.alpha,
				c0x = quad.x0, c0y = quad.y0,
				c1x = quad.x1, c1y = quad.y0,
				c2x = quad.x0, c2y = quad.y1,
				c3x = quad.x1, c3y = quad.y1,
				u0 = quad.u0, v0 = quad.v0,
				u1 = quad.u1, v1 = quad.v1,
				clipRects = clip,
			)
		}
	}

	private fun rasterTexture(view: View, raster: RasterTexture): Int? {
		val width = raster.width
		val height = raster.height
		if (width <= 0 || height <= 0 || raster.rgba.size < width * height * 4) return null
		view.rastersDrawn += raster.rgba
		return view.rasters.getOrPut(raster.rgba) {
			val filterCode = with(NativePageTextures) { filtering.current.toNativeFilter(mipmaps) }
			val texId = device.uploadTexture(
				raster.rgba,
				width,
				height,
				format = P2lRuntime.GPU_PIXEL_RGBA8_STRAIGHT,
				mipmaps = mipmaps,
				filtering = filterCode,
			)
			if (texId == 0) error("Texture $width x $height upload failed: out of memory")
			texId
		}
	}

	private fun encodePaint(view: View, paint: PaintScene?) {
		if (paint == null) {
			if (view.paintTexture != 0) {
				device.freeTexture(view.paintTexture)
				view.paintTexture = 0
			}
			view.paintSession = null
			return
		}
		if (view.paintTexture == 0 || view.paintSession !== paint.session ||
			view.paintWidth != paint.width || view.paintHeight != paint.height
		) {
			if (view.paintTexture != 0) {
				device.freeTexture(view.paintTexture)
				view.paintTexture = 0
			}
			val created = device.uploadTexture(
				pixels = null,
				width = paint.width,
				height = paint.height,
				format = P2lRuntime.GPU_PIXEL_RGBA8_PREMUL,
				mipmaps = false,
				filtering = P2lRuntime.GPU_FILTER_BILINEAR,
			)
			if (created == 0) error("Texture ${paint.width} x ${paint.height} upload failed: out of memory")
			view.paintTexture = created
			view.paintSession = paint.session
			view.paintWidth = paint.width
			view.paintHeight = paint.height
		}
		for (upload in paint.uploads) {
			if (upload.width <= 0 || upload.height <= 0 || upload.x < 0 || upload.y < 0 ||
				upload.x + upload.width > paint.width || upload.y + upload.height > paint.height
			) continue
			device.updateTexture(
				textureId = view.paintTexture,
				x = upload.x,
				y = upload.y,
				width = upload.width,
				height = upload.height,
				pixels = upload.rgba,
				format = P2lRuntime.GPU_PIXEL_RGBA8_PREMUL,
			)
		}
		val c = paint.corners
		if (c.size >= 8) {
			encoder.textureQuad(
				textureId = view.paintTexture,
				nearest = false,
				alpha = 1f,
				c0x = c[0], c0y = -c[1],
				c1x = c[2], c1y = -c[3],
				c2x = c[4], c2y = -c[5],
				c3x = c[6], c3y = -c[7],
				u0 = 0f, v0 = 0f,
				u1 = 1f, v1 = 1f,
			)
		}
	}
}
