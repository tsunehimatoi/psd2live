package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.TileTurn
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.render.CanvasGpu
import io.github.psd2live.render.MeshWireframe
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.ui.BoundingHandle
import io.github.psd2live.ui.TransformHandles
import io.github.psd2live.ui.drawTransformBox
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TextureDensity
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.TextureWorkspaceState
import io.github.psd2live.ui.state.isFoldedAtlasTile
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.utils.rgbaImageBitmap
import io.github.psd2live.ui.views.CompositedCanvas
import io.github.psd2live.ui.views.drawGpuFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Window
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min

private val DASH_GHOST = PathEffect.dashPathEffect(floatArrayOf(4f, 3f))
private val DASH_SHAPED = PathEffect.dashPathEffect(floatArrayOf(2f, 3f))
private val DASH_SAFETY = PathEffect.dashPathEffect(floatArrayOf(3f, 3f))
private val DASH_MARQUEE = PathEffect.dashPathEffect(floatArrayOf(5f, 3f))
private val HAIRLINE = Stroke(0f)

@Composable
internal fun AtlasCanvasSurface(
	vm: PSD2LiveViewModel,
	snapshot: TextureSnapshot,
	texture: TextureWorkspaceState,
	page: Int,
	pageWidth: Int,
	pageHeight: Int,
	tiles: List<WorkspaceAtlasTile>,
	selected: Set<String>,
	busy: Boolean,
	live: AtlasLiveState,
	colors: ToolColors,
	handles: TransformHandles,
	awtWindow: Window?,
	gpu: WindowGpu?,
	gpuReady: Boolean,
	renderKey: String,
	canvasOriginState: MutableState<Offset>,
	tileImages: Map<String, ImageBitmap>,
	rawPageRaster: LayerRaster?,
	rawPageBitmap: ImageBitmap?,
	masks: Map<String, Path>,
	maskCells: Map<String, FloatArray>,
	meshes: AtlasMeshes?,
	hitGrip: (Offset) -> Pair<WorkspaceAtlasTile, BoundingHandle>?,
) {
	CompositedCanvas(
		modifier = Modifier.fillMaxSize(),
		gpu = gpu,
		viewId = "$renderKey/page",
		enabled = gpuReady,
		origin = canvasOriginState,
		order = 0,
		clear = true,
		layer = null,
		liveVersion = { live.version + AtlasLiveDensityPreview.version(vm) },
	) {
		canvasOriginState.value.x
		live.fallbackTick.value
		AtlasLiveDensityPreview.readFallbackTick(vm)

		val drawnSize = IntSize(size.width.toInt(), size.height.toInt())
		if (live.viewSize != drawnSize) live.viewSize = drawnSize
		val transform = live.transform(pageWidth, pageHeight)
		AtlasPageProbe.camera = floatArrayOf(transform.left, transform.top, transform.scale)
		val pageRect = transform.rect(0f, 0f, pageWidth.toFloat(), pageHeight.toFloat())
		val draft = live.tileDrag?.takeIf { it.page == page }
		val scaling = live.densityDrag
		val turning = live.turnDrag
		val hovered = live.hovered
		val pointer = live.pointer
		val anchorDrag = live.anchorDrag
		val anchors = live.anchors
		val marquee = live.marquee
		val previewed = AtlasLiveDensityPreview.factors(vm).ifEmpty { texture.densityPreview }

		fun moved(tile: WorkspaceAtlasTile): TileFrame? {
			draft?.placements?.get(tile.layerId)?.let { (dx, dy) ->
				return TileFrame.of(tile.copy(x = dx, y = dy))
			}
			if (turning?.layerId == tile.layerId) return TileFrame.of(tile.copy(x = turning.x, y = turning.y, rotation = turning.rotation))
			previewed[tile.layerId]?.takeIf { it != 1f && scaling == null }?.let { factor ->
				return TileFrame(tile.x.toFloat(), tile.y.toFloat(), tile.width * factor, tile.height * factor, tile.rotation)
			}
			if (scaling == null || tile.layerId !in scaling.layerIds) return null
			return TileFrame.of(scaledTile(tile, scaling))
		}

		fun refused(tile: WorkspaceAtlasTile) =
			(draft != null && tile.layerId in draft.placements && draft.collides && draft.targetPage == null) ||
			(scaling?.collides == true && tile.layerId in scaling.layerIds) ||
			(turning?.layerId == tile.layerId && turning.collides)

		fun outline(frame: TileFrame): Path = live.scratchOutline.apply {
			reset()
			val c = frame.corners()
			for (k in 0..3) transform.toView(c[k * 2], c[k * 2 + 1]).let { if (k == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) }
			close()
		}

		fun bounds(tile: WorkspaceAtlasTile): Rect =
			TileTurn.bounds(tile.x.toFloat(), tile.y.toFloat(), tile.width.toFloat(), tile.height.toFloat(), tile.rotation)
				.let { Rect(it[0], it[1], it[2], it[3]) }

		val filter = if (transform.scale >= 2f) FilterQuality.None else FilterQuality.Low
		fun DrawScope.tilePixels(tile: WorkspaceAtlasTile, frame: TileFrame, alpha: Float, mask: Path?) {
			val image = tileImages[tile.layerId] ?: return
			val draw: DrawScope.() -> Unit = {
				withTransform({
					translate(frame.centre.x, frame.centre.y)
					if (frame.rotation != 0f) rotate(frame.rotation, Offset.Zero)
					scale(frame.width / tile.width, frame.height / tile.height, Offset.Zero)
					translate(-tile.width / 2f, -tile.height / 2f)
				}) {
					drawImage(image, dstSize = IntSize(tile.width, tile.height), alpha = alpha, filterQuality = filter)
				}
			}
			if (mask != null) clipPath(mask) { draw() } else draw()
		}

		drawRect(colors.windowBackground)
		clipRect {
			drawChecker(pageRect, colors.checkerLight, colors.checkerDark)
			val art = if (texture.heatmap) 0.45f else 1f
			if (tiles.any { moved(it) != null }) AtlasPageProbe.liftedDraws.incrementAndGet()
			if (gpuReady) {
				val w = size.width.toInt()
				val h = size.height.toInt()
				val viewport = CanvasViewport(transform.scale.toDouble(), transform.left.toDouble(), transform.top.toDouble(), pageWidth.toFloat(), pageHeight.toFloat())
				val liftedKey = tiles.mapNotNull { tile -> moved(tile)?.let { tile.layerId to it } }
				CanvasGpu.draw(awtWindow, renderKey, listOf(snapshot, page, w, h, viewport, texture.showPage, texture.heatmap, texture.showMeshes, meshes,
					selected, liftedKey, tiles, colors.accent, colors.textPrimary, rawPageRaster)) {
					live.overlayCache.scene(AtlasSceneInput(snapshot, tiles, w, h, viewport, texture.showPage, texture.heatmap,
						meshes?.takeIf { texture.showMeshes }, maskCells, selected,
						colors.textPrimary.copy(alpha = 0.35f).toArgb(), colors.accent.copy(alpha = 0.9f).toArgb(), rawPageRaster), ::moved)
						.also { if (liftedKey.isNotEmpty()) AtlasPageProbe.liftedGpuFrames.incrementAndGet() }
				}?.let { drawGpuFrame(it) }
			} else withTransform({ translate(transform.left, transform.top); scale(transform.scale, transform.scale, Offset.Zero) }) {
				if (texture.showPage) {
					if (tiles.isEmpty()) rawPageBitmap?.let { drawImage(it, dstSize = IntSize(pageWidth, pageHeight), alpha = art, filterQuality = filter) }
					else for (tile in tiles) if (moved(tile) == null) tilePixels(tile, TileFrame.of(tile), art, masks[tile.layerId])
				}
			}
			drawRect(colors.border, pageRect.topLeft, pageRect.size, style = Stroke(1f))
			val safetyMargin = snapshot.atlas.config.safetyMarginPx.toFloat()
			val hoveredGrip = if (draft == null && scaling == null && turning == null && !busy) {
				pointer?.let { hitGrip(it) }
			} else null
			for (tile in tiles) {
				val lifted = moved(tile)
				val path = outline(TileFrame.of(tile))
				if (texture.heatmap && lifted == null && !gpuReady) drawPath(path, heatColor(TextureDensity.heat(snapshot.texelsPerCanvasUnit(tile))).copy(alpha = 0.55f))
				val isSelected = tile.layerId in selected
				val isHovered = tile.layerId == hovered
				if (lifted != null) {
					drawPath(path, colors.textMuted.copy(alpha = 0.6f), style = Stroke(1f, pathEffect = DASH_GHOST))
					continue
				}
				if (texture.showOutlines || isSelected || isHovered) {
					val color = when {
						isSelected -> colors.accent
						isHovered -> colors.textPrimary
						else -> colors.textMuted.copy(alpha = 0.7f)
					}
					drawPath(path, color, style = Stroke(if (isSelected) 2f else 1f, pathEffect = if (tile.shaped && !isSelected) DASH_SHAPED else null))
				}
				if ((isSelected || isHovered) && safetyMargin > 0f) {
					val expandedFrame = TileFrame(
						x = tile.x - safetyMargin,
						y = tile.y - safetyMargin,
						width = tile.width + safetyMargin * 2f,
						height = tile.height + safetyMargin * 2f,
						rotation = tile.rotation,
					)
					val marginColor = if (isSelected) colors.warning.copy(alpha = 0.72f) else colors.warning.copy(alpha = 0.45f)
					drawPath(outline(expandedFrame), marginColor, style = Stroke(1f, pathEffect = DASH_SAFETY))
				}
				val rect = bounds(tile).let { transform.rect(it.left, it.top, it.width, it.height) }
				val badge = (6.dp.toPx()).coerceAtMost(min(rect.width, rect.height) / 2.5f)
				if (tile.locked && badge >= 3f) {
					drawRoundRect(colors.highlight, Offset(rect.right - badge * 1.25f, rect.top + badge * 0.25f), Size(badge, badge), CornerRadius(badge / 4f))
				}
				if (isFoldedAtlasTile(snapshot, tile)) {
					val tagW = 14.dp.toPx().coerceAtLeast(rect.width.coerceAtMost(24.dp.toPx()))
					val tagH = 8.dp.toPx()
					val tagPos = Offset(rect.left, (rect.top - tagH - 2f).coerceAtLeast(pageRect.top + 2f))
					drawRoundRect(colors.panelElevated.copy(alpha = 0.9f), tagPos, Size(tagW, tagH), CornerRadius(2.dp.toPx()))
					drawRoundRect(colors.accent.copy(alpha = 0.85f), tagPos, Size(tagW, tagH), CornerRadius(2.dp.toPx()), style = Stroke(1f))
				}
				if (isSelected && draft == null && scaling == null && turning == null && !busy) {
					val over = hoveredGrip?.takeIf { it.first.layerId == tile.layerId }?.second
					drawTransformBox(boxOf(TileFrame.of(tile), transform, anchors[tile.layerId]),
						if (anchorDrag == tile.layerId) BoundingHandle.ANCHOR else over ?: BoundingHandle.NONE, colors, handles, outline = false, pointer = pointer)
				}
			}
			if (texture.showMeshes && meshes != null && !gpuReady) {
				withTransform({ translate(transform.left, transform.top); scale(transform.scale, transform.scale, Offset.Zero) }) {
					for (tile in tiles) {
						val path = meshes.paths[tile.layerId] ?: continue
						val chosen = tile.layerId in selected
						val lifted = moved(tile)
						val committed = TileFrame.of(snapshot.tilesByLayer[tile.layerId] ?: tile)
						val target = lifted ?: TileFrame.of(tile)
						val color = if (chosen || lifted != null) colors.accent.copy(alpha = 0.9f) else colors.textPrimary.copy(alpha = 0.35f)
						if (committed == target) drawPath(path, color, style = HAIRLINE)
						else withTransform({
							translate(target.centre.x, target.centre.y)
							if (target.rotation != 0f) rotate(target.rotation, Offset.Zero)
							scale(target.width / committed.width, target.height / committed.height, Offset.Zero)
							if (committed.rotation != 0f) rotate(-committed.rotation, Offset.Zero)
							translate(-committed.centre.x, -committed.centre.y)
						}) { drawPath(path, color, style = HAIRLINE) }
					}
				}
			}
			for (tile in tiles) {
				val at = moved(tile) ?: continue
				if (texture.showPage && !gpuReady) withTransform({ translate(transform.left, transform.top); scale(transform.scale, transform.scale, Offset.Zero) }) {
					tilePixels(tile, at, 1f, null)
				}
				val path = outline(at)
				val color = if (refused(tile)) colors.error else colors.accent
				if (!texture.showPage) drawPath(path, color.copy(alpha = 0.18f))
				drawPath(path, color, style = Stroke(2f))
			}
			marquee?.let { box ->
				drawRect(colors.accent.copy(alpha = 0.12f), box.topLeft, box.size)
				drawRect(colors.accent, box.topLeft, box.size, style = Stroke(1f, pathEffect = DASH_MARQUEE))
			}
		}
	}
}

private fun DrawScope.drawChecker(rect: Rect, light: Color, dark: Color) {
	val left = max(rect.left, 0f)
	val top = max(rect.top, 0f)
	val right = min(rect.right, size.width)
	val bottom = min(rect.bottom, size.height)
	if (right <= left || bottom <= top) return
	drawRect(checkerBrush(Math.round(8.dp.toPx()).coerceAtLeast(1), light, dark), Offset(left, top), Size(right - left, bottom - top))
}

private var checkerCache: Pair<Triple<Int, Color, Color>, ShaderBrush>? = null

private fun checkerBrush(cell: Int, light: Color, dark: Color): ShaderBrush {
	val key = Triple(cell, light, dark)
	checkerCache?.takeIf { it.first == key }?.let { return it.second }
	val image = ImageBitmap(cell * 2, cell * 2)
	androidx.compose.ui.graphics.Canvas(image).apply {
		val paint = Paint()
		paint.color = dark
		drawRect(0f, 0f, cell * 2f, cell * 2f, paint)
		paint.color = light
		drawRect(cell.toFloat(), 0f, cell * 2f, cell.toFloat(), paint)
		drawRect(0f, cell.toFloat(), cell.toFloat(), cell * 2f, paint)
	}
	val brush = ShaderBrush(ImageShader(image, TileMode.Repeated, TileMode.Repeated))
	checkerCache = key to brush
	return brush
}

@Composable
internal fun rememberAtlasMeshes(state: PSD2LiveState, snapshot: TextureSnapshot, page: Int): AtlasMeshes? {
	val model = state.previewModel
	val built by produceState<Pair<Any, AtlasMeshes>?>(null, model, snapshot, page) {
		if (model == null || !snapshot.matches(model.atlas)) return@produceState
		val key = Triple(model, snapshot, page)
		value = key to withContext(Dispatchers.Default) {
			val pageEntry = model.atlas.pages.getOrNull(page) ?: return@withContext AtlasMeshes(emptyMap(), emptyMap())
			val paths = HashMap<String, Path>()
			val segments = HashMap<String, ArrayList<Float>>()
			for (drawable in model.rig.puppet.drawables) {
				val mesh = drawable.mesh ?: continue
				if (drawable.texturePage != page) continue
				val layerId = model.rig.layerIdByDrawableId[drawable.id.raw] ?: continue
				val path = paths.getOrPut(layerId) { Path() }
				val lines = segments.getOrPut(layerId) { ArrayList() }
				val uv = mesh.uvs
				val edges = MeshWireframe.uniqueEdges(mesh.indices)
				for (e in edges.indices step 2) {
					val a = edges[e]
					val b = edges[e + 1]
					if (a * 2 + 1 >= uv.size || b * 2 + 1 >= uv.size) continue
					val ax = uv[a * 2] * pageEntry.width
					val ay = uv[a * 2 + 1] * pageEntry.height
					val bx = uv[b * 2] * pageEntry.width
					val by = uv[b * 2 + 1] * pageEntry.height
					path.moveTo(ax, ay)
					path.lineTo(bx, by)
					lines += ax
					lines += -ay
					lines += bx
					lines += -by
				}
			}
			AtlasMeshes(paths, segments.mapValues { it.value.toFloatArray() })
		}
	}
	return built?.takeIf { it.first == Triple(model, snapshot, page) }?.second
}

@Composable
internal fun rememberRawPageRaster(snapshot: TextureSnapshot, page: Int, enabled: Boolean): LayerRaster? {
	val value by produceState<LayerRaster?>(null, snapshot, page, enabled) {
		value = if (!enabled) null else withContext(Dispatchers.Default) {
			runCatching {
				val decoded = PngCodec.read(snapshot.pagePng(page))
				LayerRaster(decoded.width, decoded.height, decoded.rgba)
			}.getOrNull()
		}
	}
	return value
}

@Composable
internal fun rememberTileImages(snapshot: TextureSnapshot, page: Int, enabled: Boolean): Map<String, ImageBitmap> {
	val value by produceState(emptyMap<String, ImageBitmap>(), snapshot, page, enabled) {
		value = if (!enabled) emptyMap() else withContext(Dispatchers.Default) {
			snapshot.tiles(page).mapNotNull { tile ->
				val raster = snapshot.tileRaster(tile.layerId) ?: return@mapNotNull null
				tile.layerId to synchronized(tileImageCache) {
					tileImageCache.getOrPut(raster.rgba) { rgbaImageBitmap(raster.width, raster.height, raster.rgba) }
				}
			}.toMap()
		}
	}
	return value
}

private val tileImageCache = WeakHashMap<ByteArray, ImageBitmap>()
