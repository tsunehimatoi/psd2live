/** Composited canvas renderer and image/mesh caches for the texture atlas page view. */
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
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.scene.ArtMeshNode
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
import io.github.psd2live.ui.utils.toImageBitmapFast
import io.github.psd2live.ui.views.CompositedCanvas
import io.github.psd2live.ui.views.drawGpuFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Window
import java.awt.image.BufferedImage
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
	bakedPageImage: BufferedImage?,
	bakedPageBitmap: ImageBitmap?,
	hasPendingTiles: Boolean,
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
			if (turning?.layerId == tile.layerId) {
				return TileFrame.of(
					tile.copy(
						x = turning.x,
						y = turning.y,
						width = turning.width,
						height = turning.height,
						rotation = turning.rotation,
						rotatedOffsetX = 0f,
						rotatedOffsetY = 0f,
					),
				)
			}
			previewed[tile.layerId]?.takeIf { it != 1f && scaling == null }?.let { factor ->
				val base = TileFrame.of(tile)
				return TileFrame(
					x = tile.x.toFloat(),
					y = tile.y.toFloat(),
					width = tile.width * factor,
					height = tile.height * factor,
					rotation = base.rotation,
					contentWidth = base.contentWidth * factor,
					contentHeight = base.contentHeight * factor,
					rotatedOffsetX = base.rotatedOffsetX * factor,
					rotatedOffsetY = base.rotatedOffsetY * factor,
				)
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
			Rect(tile.x.toFloat(), tile.y.toFloat(), (tile.x + tile.width).toFloat(), (tile.y + tile.height).toFloat())

		val filter = if (transform.scale >= 2f) FilterQuality.None else FilterQuality.Low
		fun DrawScope.tilePixels(tile: WorkspaceAtlasTile, frame: TileFrame, alpha: Float) {
			if (tile.kind == AtlasIslandKind.EMPTY_COLLAPSED) return
			if (tile.kind == AtlasIslandKind.SOLID_COLLAPSED) {
				val r = ((tile.collapsedRgba ushr 24) and 0xFF) / 255f
				val g = ((tile.collapsedRgba ushr 16) and 0xFF) / 255f
				val b = ((tile.collapsedRgba ushr 8) and 0xFF) / 255f
				val a = ((tile.collapsedRgba and 0xFF) / 255f) * alpha
				if (a > 0f) drawRect(Color(r, g, b, a), Offset(frame.x, frame.y), Size(frame.width, frame.height))
				return
			}
			val image = tileImages[tile.layerId] ?: return
			val srcX: Int
			val srcY: Int
			val srcW: Int
			val srcH: Int
			if (tile.sourceWidth > 0 && tile.sourceHeight > 0) {
				srcX = tile.sourceX.coerceIn(0, (image.width - 1).coerceAtLeast(0))
				srcY = tile.sourceY.coerceIn(0, (image.height - 1).coerceAtLeast(0))
				srcW = tile.sourceWidth.coerceIn(1, (image.width - srcX).coerceAtLeast(1))
				srcH = tile.sourceHeight.coerceIn(1, (image.height - srcY).coerceAtLeast(1))
			} else {
				srcX = 0; srcY = 0; srcW = image.width.coerceAtLeast(1); srcH = image.height.coerceAtLeast(1)
			}
			val drawBody: DrawScope.() -> Unit = {
				withTransform({
					translate(frame.centre.x, frame.centre.y)
					if (frame.rotation != 0f) rotate(frame.rotation, Offset.Zero)
					scale(frame.contentWidth / srcW, frame.contentHeight / srcH, Offset.Zero)
					translate(-srcW / 2f, -srcH / 2f)
				}) {
					drawImage(
						image,
						srcOffset = IntOffset(srcX, srcY),
						srcSize = IntSize(srcW, srcH),
						dstSize = IntSize(srcW, srcH),
						alpha = alpha,
						filterQuality = filter,
					)
				}
			}
			if (frame.rotatedOffsetX != 0f || frame.rotatedOffsetY != 0f) {
				clipRect(frame.x, frame.y, frame.x + frame.width, frame.y + frame.height) { drawBody() }
			} else {
				drawBody()
			}
		}

		drawRect(colors.windowBackground)
		clipRect {
			drawChecker(pageRect, colors.checkerLight, colors.checkerDark)
			val art = if (texture.heatmap) 0.45f else 1f
			val hasLifted = tiles.any { moved(it) != null }
			if (hasLifted) AtlasPageProbe.liftedDraws.incrementAndGet()
			if (gpuReady) {
				val w = size.width.toInt()
				val h = size.height.toInt()
				val viewport = CanvasViewport(transform.scale.toDouble(), transform.left.toDouble(), transform.top.toDouble(), pageWidth.toFloat(), pageHeight.toFloat())
				val liftedKey = tiles.mapNotNull { tile -> moved(tile)?.let { tile.layerId to it } }
				CanvasGpu.draw(awtWindow, renderKey, listOf(snapshot, page, w, h, viewport, texture.showPage, texture.heatmap, texture.showMeshes, meshes,
					selected, liftedKey, tiles, colors.accent, colors.textPrimary, rawPageRaster, bakedPageImage, hasPendingTiles)) {
					live.overlayCache.scene(AtlasSceneInput(snapshot, tiles, w, h, viewport, texture.showPage, texture.heatmap,
						meshes?.takeIf { texture.showMeshes }, selected,
						colors.textPrimary.copy(alpha = 0.35f).toArgb(), colors.accent.copy(alpha = 0.9f).toArgb(),
						rawPageRaster, bakedPageImage, hasPendingTiles), ::moved)
						.also { if (liftedKey.isNotEmpty()) AtlasPageProbe.liftedGpuFrames.incrementAndGet() }
				}?.let { drawGpuFrame(it) }
			} else withTransform({ translate(transform.left, transform.top); scale(transform.scale, transform.scale, Offset.Zero) }) {
				if (texture.showPage) {
					if (!hasLifted && !hasPendingTiles && bakedPageBitmap != null) {
						drawImage(bakedPageBitmap, dstSize = IntSize(pageWidth, pageHeight), alpha = art, filterQuality = filter)
					} else if (tiles.isEmpty()) {
						rawPageBitmap?.let { drawImage(it, dstSize = IntSize(pageWidth, pageHeight), alpha = art, filterQuality = filter) }
					} else {
						for (tile in tiles) if (moved(tile) == null) tilePixels(tile, TileFrame.of(tile), art)
					}
				}
			}
			drawRect(colors.border, pageRect.topLeft, pageRect.size, style = Stroke(1f))
			val safetyMargin = snapshot.atlas.config.safetyMarginPx.toFloat()
			val appState = vm.state.value
			val activePlan = appState.atlas.plan
			val sceneMeshes = appState.scene.meshes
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
					val expandedFrame = TileFrame.of(tile).expanded(safetyMargin)
					val marginColor = if (isSelected) colors.warning.copy(alpha = 0.72f) else colors.warning.copy(alpha = 0.45f)
					drawPath(outline(expandedFrame), marginColor, style = Stroke(1f, pathEffect = DASH_SAFETY))
				}
				val rect = bounds(tile).let { transform.rect(it.left, it.top, it.width, it.height) }
				val badge = (6.dp.toPx()).coerceAtMost(min(rect.width, rect.height) / 2.5f)
				if (tile.locked && badge >= 3f) {
					drawRoundRect(colors.highlight, Offset(rect.right - badge * 1.25f, rect.top + badge * 0.25f), Size(badge, badge), CornerRadius(badge / 4f))
				}
				val collapsedBadge = resolveCollapsedIslandBadge(activePlan, sceneMeshes, snapshot, tile)
				if (collapsedBadge != null) {
					drawCollapsedIslandBadge(rect, pageRect, collapsedBadge, isSelected, isHovered, colors)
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
							scale(target.contentWidth / committed.contentWidth.coerceAtLeast(1e-4f),
								target.contentHeight / committed.contentHeight.coerceAtLeast(1e-4f), Offset.Zero)
							if (committed.rotation != 0f) rotate(-committed.rotation, Offset.Zero)
							translate(-committed.centre.x, -committed.centre.y)
						}) { drawPath(path, color, style = HAIRLINE) }
					}
				}
			}
			for (tile in tiles) {
				val at = moved(tile) ?: continue
				if (texture.showPage && !gpuReady) withTransform({ translate(transform.left, transform.top); scale(transform.scale, transform.scale, Offset.Zero) }) {
					tilePixels(tile, at, 1f)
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
internal fun rememberBakedPageBitmap(image: BufferedImage?, enabled: Boolean): ImageBitmap? {
	val value by produceState<ImageBitmap?>(null, image, enabled) {
		value = if (!enabled || image == null) null else withContext(Dispatchers.Default) {
			image.toImageBitmapFast()
		}
	}
	return value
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

internal data class CollapsedIslandBadgeInfo(
	val kind: AtlasIslandKind,
	val collapsedRgba: Int,
)

/**
 * Resolves whether [tile] is a collapsed uniform solid or empty UV island from the authoritative
 * [AtlasLayoutPlan] (falling back to [isFoldedAtlasTile] only when no plan is materialized yet).
 */
internal fun resolveCollapsedIslandBadge(
	plan: AtlasLayoutPlan?,
	meshes: List<ArtMeshNode>,
	snapshot: TextureSnapshot,
	tile: WorkspaceAtlasTile,
): CollapsedIslandBadgeInfo? {
	if (plan != null) {
		val meshId = meshes.firstOrNull { it.layerId == tile.layerId || it.id == tile.layerId }?.id
		val placement = (meshId?.let(plan::placementForMesh))
			?: plan.placementForMesh(tile.layerId)
			?: plan.placements[tile.layerId]
		if (placement != null) {
			return when (placement.kind) {
				AtlasIslandKind.SOLID_COLLAPSED,
				AtlasIslandKind.EMPTY_COLLAPSED,
				-> CollapsedIslandBadgeInfo(placement.kind, placement.collapsedRgba)
				AtlasIslandKind.NORMAL -> null
			}
		}
	}
	return if (isFoldedAtlasTile(snapshot, tile)) {
		CollapsedIslandBadgeInfo(AtlasIslandKind.SOLID_COLLAPSED, 0)
	} else {
		null
	}
}

private fun DrawScope.drawCollapsedIslandBadge(
	tileRect: Rect,
	pageRect: Rect,
	badge: CollapsedIslandBadgeInfo,
	isSelected: Boolean,
	isHovered: Boolean,
	colors: ToolColors,
) {
	val pad = 2.dp.toPx()
	val badgeH = 10.dp.toPx()
	val badgeW = if (badge.kind == AtlasIslandKind.SOLID_COLLAPSED) 18.dp.toPx() else 14.dp.toPx()
	val corner = CornerRadius(3.dp.toPx())
	val minX = pageRect.left + pad
	val maxX = (pageRect.right - badgeW - pad).coerceAtLeast(minX)
	val tagX = tileRect.left.coerceIn(minX, maxX)
	val preferredY = tileRect.top - badgeH - pad
	val tagY = if (preferredY >= pageRect.top + pad) {
		preferredY
	} else {
		(tileRect.bottom + pad).coerceAtMost((pageRect.bottom - badgeH - pad).coerceAtLeast(pageRect.top + pad))
	}
	val tagPos = Offset(tagX, tagY)

	val isSolid = badge.kind == AtlasIslandKind.SOLID_COLLAPSED
	val borderColor = when {
		isSelected -> colors.accent
		isHovered -> colors.textPrimary
		isSolid -> colors.highlight.copy(alpha = 0.90f)
		else -> colors.textMuted.copy(alpha = 0.85f)
	}

	// Highlight tiny collapsed footprints (e.g. 1x1 empty dot or 5x5 solid swatch) so they stay visible at fit zoom.
	val minSpotPx = 10.dp.toPx()
	if (tileRect.width < minSpotPx || tileRect.height < minSpotPx) {
		val center = tileRect.center
		val haloRadius = (max(tileRect.width, tileRect.height) * 0.5f + 3.dp.toPx()).coerceAtLeast(4.dp.toPx())
		drawCircle(
			color = borderColor.copy(alpha = 0.65f),
			radius = haloRadius,
			center = center,
			style = Stroke(1f, pathEffect = if (isSolid) null else DASH_SHAPED),
		)
	}

	drawRoundRect(
		color = colors.panelElevated.copy(alpha = 0.94f),
		topLeft = tagPos,
		size = Size(badgeW, badgeH),
		cornerRadius = corner,
	)
	drawRoundRect(
		color = borderColor,
		topLeft = tagPos,
		size = Size(badgeW, badgeH),
		cornerRadius = corner,
		style = Stroke(if (isSelected) 1.25f else 1f, pathEffect = if (isSolid || isSelected) null else DASH_SHAPED),
	)

	val innerPad = 2.dp.toPx()
	if (isSolid) {
		val swatchSize = badgeH - innerPad * 2f
		val swatchPos = Offset(tagPos.x + innerPad, tagPos.y + innerPad)
		val swatchColor = if (badge.collapsedRgba != 0) {
			val r = ((badge.collapsedRgba ushr 24) and 0xFF) / 255f
			val g = ((badge.collapsedRgba ushr 16) and 0xFF) / 255f
			val b = ((badge.collapsedRgba ushr 8) and 0xFF) / 255f
			val a = ((badge.collapsedRgba and 0xFF) / 255f).coerceAtLeast(0.25f)
			Color(red = r, green = g, blue = b, alpha = a)
		} else {
			colors.highlight
		}
		drawRoundRect(
			color = swatchColor,
			topLeft = swatchPos,
			size = Size(swatchSize, swatchSize),
			cornerRadius = CornerRadius(1.5.dp.toPx()),
		)
		drawRoundRect(
			color = colors.border.copy(alpha = 0.85f),
			topLeft = swatchPos,
			size = Size(swatchSize, swatchSize),
			cornerRadius = CornerRadius(1.5.dp.toPx()),
			style = Stroke(0.75f),
		)
		val dotCx = tagPos.x + innerPad + swatchSize + (badgeW - innerPad * 2f - swatchSize) * 0.5f
		val dotCy = tagPos.y + badgeH * 0.5f
		drawCircle(
			color = if (isSelected) colors.accent else colors.highlight,
			radius = 1.8.dp.toPx(),
			center = Offset(dotCx, dotCy),
		)
	} else {
		val glyphRadius = (badgeH - innerPad * 2f) * 0.42f
		val center = Offset(tagPos.x + badgeW * 0.5f, tagPos.y + badgeH * 0.5f)
		val glyphColor = when {
			isSelected -> colors.accent
			isHovered -> colors.warning
			else -> colors.textMuted
		}
		drawCircle(
			color = glyphColor,
			radius = glyphRadius,
			center = center,
			style = Stroke(1f),
		)
		val slashDelta = glyphRadius * 0.72f
		drawLine(
			color = glyphColor,
			start = Offset(center.x - slashDelta, center.y + slashDelta),
			end = Offset(center.x + slashDelta, center.y - slashDelta),
			strokeWidth = 1f,
		)
	}
}
