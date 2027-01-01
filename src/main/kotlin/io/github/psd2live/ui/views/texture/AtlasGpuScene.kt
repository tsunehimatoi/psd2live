/**
 * GPU scene builder and standing-item cache for rendering atlas page tiles, heatmaps, and mesh wireframes.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.toArgb
import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.core.TileTurn
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.render.AtlasScene
import io.github.psd2live.render.FillBatch
import io.github.psd2live.render.ImageTexture
import io.github.psd2live.render.LineBatch
import io.github.psd2live.render.OverlayItem
import io.github.psd2live.render.OverlayScene
import io.github.psd2live.render.RasterTexture
import io.github.psd2live.render.TextureQuad
import io.github.psd2live.ui.state.TextureDensity
import io.github.psd2live.ui.state.TextureSnapshot
import java.awt.image.BufferedImage

/*
 * The atlas page on the GPU renderer: what the page shows of its tiles - their pixels, the density heatmap and the
 * mesh wireframes - as one [AtlasScene], drawn off the UI thread like the edit canvas's artwork. The light marks
 * over it (outlines, selection, grips, the selection box) stay Compose drawing, so a hover redraws no texel.
 *
 * World units are page pixels with y up: page pixel (x, y) is world (x, -y), as the renderer's paint document is.
 */

/**
 * Each tile's mesh wireframe on a page: [paths] in page pixels for the software painter, [segments] (x0, y0, x1, y1
 * per edge, world units) for the GPU, both with every edge once.
 */
internal class AtlasMeshes(val paths: Map<String, Path>, val segments: Map<String, FloatArray>)

/** Everything of the page's look that the GPU frame holds; a frame is drawn again only when one of these changes. */
internal class AtlasSceneInput(
	val snapshot: TextureSnapshot,
	val tiles: List<WorkspaceAtlasTile>,
	val width: Int,
	val height: Int,
	val viewport: CanvasViewport,
	val showPage: Boolean,
	val heatmap: Boolean,
	val meshes: AtlasMeshes?,
	val selected: Set<String>,
	val wireColor: Int,
	val accentColor: Int,
	val fallbackPage: io.github.psd2live.document.art.LayerRaster? = null,
	val bakedPageImage: BufferedImage? = null,
	val hasPendingTiles: Boolean = false,
)

/**
 * Where a tile shows on an atlas page: `[x..x+width, y..y+height]` is its post-rotation AABB in page pixels
 * (matching [io.github.psd2live.document.atlas.AtlasIslandPlacement]), while its unrotated source crop of size
 * `([contentWidth], [contentHeight])` is turned [rotation] degrees clockwise about [centre].
 */
internal data class TileFrame(
	val x: Float,
	val y: Float,
	val width: Float,
	val height: Float,
	val rotation: Float,
	val contentWidth: Float = width,
	val contentHeight: Float = height,
	val rotatedOffsetX: Float = 0f,
	val rotatedOffsetY: Float = 0f,
) {
	/** Center of the rotated source crop on the page (pivot of [rotation]). */
	val centre: Offset get() = Offset(x + width / 2f - rotatedOffsetX, y + height / 2f - rotatedOffsetY)
	private val unrotX: Float get() = centre.x - contentWidth / 2f
	private val unrotY: Float get() = centre.y - contentHeight / 2f

	fun toPage(tx: Float, ty: Float): FloatArray =
		TileTurn.toPage(unrotX, unrotY, contentWidth, contentHeight, rotation, tx, ty)

	fun toTile(px: Float, py: Float): FloatArray =
		TileTurn.toTile(unrotX, unrotY, contentWidth, contentHeight, rotation, px, py)

	/** Top left, top right, bottom right, bottom left of the oriented source crop, page pixels. */
	fun corners(): FloatArray = TileTurn.corners(unrotX, unrotY, contentWidth, contentHeight, rotation)

	fun contains(px: Float, py: Float): Boolean {
		if (px < x || py < y || px >= x + width || py >= y + height) return false
		val local = toTile(px, py)
		return local[0] >= 0f && local[1] >= 0f && local[0] < contentWidth && local[1] < contentHeight
	}

	/** Expands both the post-rotation AABB and oriented source frame uniformly by [margin] pixels. */
	fun expanded(margin: Float): TileFrame = copy(
		x = x - margin,
		y = y - margin,
		width = width + margin * 2f,
		height = height + margin * 2f,
		contentWidth = contentWidth + margin * 2f,
		contentHeight = contentHeight + margin * 2f,
	)

	/** The page point [from] shows at ([px], [py]), where this frame shows the same point of the tile. */
	fun retarget(from: TileFrame, px: Float, py: Float): FloatArray {
		val local = from.toTile(px, py)
		val sx = if (from.contentWidth > 1e-4f) contentWidth / from.contentWidth else 1f
		val sy = if (from.contentHeight > 1e-4f) contentHeight / from.contentHeight else 1f
		return toPage(local[0] * sx, local[1] * sy)
	}

	companion object {
		fun of(tile: WorkspaceAtlasTile): TileFrame {
			val (cw, ch) = tile.unrotatedContentSize()
			val normal = tile.kind == AtlasIslandKind.NORMAL
			return TileFrame(
				x = tile.x.toFloat(),
				y = tile.y.toFloat(),
				width = tile.width.toFloat(),
				height = tile.height.toFloat(),
				rotation = if (normal) tile.rotation else 0f,
				contentWidth = cw,
				contentHeight = ch,
				rotatedOffsetX = if (normal) tile.rotatedOffsetX else 0f,
				rotatedOffsetY = if (normal) tile.rotatedOffsetY else 0f,
			)
		}
	}
}

/**
 * Memoizes the world-space standing [OverlayItem]s of an atlas page across camera pan, zoom, and
 * pointer-move frames during tile drag.
 *
 * The standing page scene is keyed by `liftedIds: Set<String>` (NOT by lifted frame positions), so
 * dragging one or more tiles rebuilds ONLY the lifted tile quads/wires on each pointer-move frame
 * instead of rebuilding every standing tile on the page.
 */
internal class AtlasOverlaySceneCache {
	private data class StandingKey(
		val snapshot: TextureSnapshot,
		val tiles: List<WorkspaceAtlasTile>,
		val showPage: Boolean,
		val heatmap: Boolean,
		val meshes: AtlasMeshes?,
		val selected: Set<String>,
		val wireColor: Int,
		val accentColor: Int,
		val nearest: Boolean,
		val liftedIds: Set<String>,
		val fallbackPage: io.github.psd2live.document.art.LayerRaster?,
		val bakedPageImage: BufferedImage?,
		val hasPendingTiles: Boolean,
	)

	private var cachedStandingKey: StandingKey? = null
	private var cachedStandingItems: List<OverlayItem>? = null
	private var cachedLiftedFrames: List<Pair<String, TileFrame>>? = null
	private var cachedOverlay: OverlayScene? = null

	/** Builds or reuses the world-space [OverlayScene] for [input] and wraps it with the current viewport. */
	fun scene(input: AtlasSceneInput, moved: (WorkspaceAtlasTile) -> TileFrame?): AtlasScene {
		val nearest = input.viewport.scale >= 2.0
		val lifted = ArrayList<Pair<WorkspaceAtlasTile, TileFrame>>()
		val liftedKey = ArrayList<Pair<String, TileFrame>>()
		val liftedIds = HashSet<String>()
		for (tile in input.tiles) {
			val frame = moved(tile) ?: continue
			lifted += tile to frame
			liftedKey += tile.layerId to frame
			liftedIds += tile.layerId
		}
		val standingKey = StandingKey(
			snapshot = input.snapshot,
			tiles = input.tiles,
			showPage = input.showPage,
			heatmap = input.heatmap,
			meshes = input.meshes,
			selected = input.selected,
			wireColor = input.wireColor,
			accentColor = input.accentColor,
			nearest = nearest,
			liftedIds = liftedIds,
			fallbackPage = input.fallbackPage,
			bakedPageImage = input.bakedPageImage,
			hasPendingTiles = input.hasPendingTiles,
		)
		val standingSame = standingKey == cachedStandingKey && cachedStandingItems != null
		if (standingSame && liftedKey == cachedLiftedFrames && cachedOverlay != null) {
			return AtlasScene(input.width, input.height, input.viewport, cachedOverlay!!)
		}
		val standingItems = if (standingSame) {
			cachedStandingItems!!
		} else {
			buildStandingAtlasItems(input, nearest, liftedIds).also {
				cachedStandingKey = standingKey
				cachedStandingItems = it
			}
		}
		val overlay = if (lifted.isEmpty()) {
			OverlayScene(standingItems)
		} else {
			val combined = ArrayList<OverlayItem>(standingItems.size + lifted.size * 2)
			combined.addAll(standingItems)
			appendLiftedAtlasItems(combined, input, nearest, lifted)
			OverlayScene(combined)
		}
		cachedLiftedFrames = liftedKey
		cachedOverlay = overlay
		return AtlasScene(input.width, input.height, input.viewport, overlay)
	}

	/** Clears the cached overlay scene (for tests or disposal). */
	fun clear() {
		cachedStandingKey = null
		cachedStandingItems = null
		cachedLiftedFrames = null
		cachedOverlay = null
	}
}

private fun worldCorners(frame: TileFrame): FloatArray =
	frame.corners().also { c -> for (i in 1 until 8 step 2) c[i] = -c[i] }

private fun collapsedRgbaToArgb(rgba: Int, alphaScale: Float): Int {
	val r = (rgba ushr 24) and 0xFF
	val g = (rgba ushr 16) and 0xFF
	val b = (rgba ushr 8) and 0xFF
	val a = Math.round(((rgba and 0xFF) * alphaScale)).coerceIn(0, 255)
	return (a shl 24) or (r shl 16) or (g shl 8) or b
}

private fun tilePixelsItem(
	input: AtlasSceneInput,
	nearest: Boolean,
	tile: WorkspaceAtlasTile,
	frame: TileFrame,
	alpha: Float,
): OverlayItem? {
	if (tile.kind == AtlasIslandKind.EMPTY_COLLAPSED) return null
	val corners = worldCorners(frame)
	if (tile.kind == AtlasIslandKind.SOLID_COLLAPSED) {
		val argb = collapsedRgbaToArgb(tile.collapsedRgba, alpha)
		return if ((argb ushr 24) == 0) null else FillBatch(argb, listOf(corners))
	}
	val raster = input.snapshot.tileRaster(tile.layerId) ?: return null
	val u0: Float
	val v0: Float
	val u1: Float
	val v1: Float
	if (tile.sourceWidth > 0 && tile.sourceHeight > 0 && raster.width > 0 && raster.height > 0) {
		u0 = (tile.sourceX.toFloat() / raster.width).coerceIn(0f, 1f)
		v0 = (tile.sourceY.toFloat() / raster.height).coerceIn(0f, 1f)
		u1 = ((tile.sourceX + tile.sourceWidth).toFloat() / raster.width).coerceIn(u0, 1f)
		v1 = ((tile.sourceY + tile.sourceHeight).toFloat() / raster.height).coerceIn(v0, 1f)
	} else {
		u0 = 0f; v0 = 0f; u1 = 1f; v1 = 1f
	}
	val clip = if (frame.rotatedOffsetX != 0f || frame.rotatedOffsetY != 0f) {
		floatArrayOf(frame.x, -frame.y, frame.x + frame.width, -(frame.y + frame.height))
	} else null
	return TextureQuad(
		RasterTexture(raster.width, raster.height, raster.rgba),
		corners[0], corners[1], corners[4], corners[5],
		u0 = u0, v0 = v0, u1 = u1, v1 = v1,
		alpha = alpha, nearest = nearest, clip = clip, corners = corners,
	)
}

private fun tileWiresItem(
	input: AtlasSceneInput,
	tile: WorkspaceAtlasTile,
	frame: TileFrame,
	argb: Int,
): OverlayItem? {
	val segments = input.meshes?.segments?.get(tile.layerId) ?: return null
	val committed = TileFrame.of(input.snapshot.tilesByLayer[tile.layerId] ?: tile)
	val drawn = if (committed == frame) segments else FloatArray(segments.size).also { out ->
		for (i in segments.indices step 2) {
			val p = frame.retarget(committed, segments[i], -segments[i + 1])
			out[i] = p[0]; out[i + 1] = -p[1]
		}
	}
	return LineBatch(argb, 1f, drawn)
}

private fun buildStandingAtlasItems(
	input: AtlasSceneInput,
	nearest: Boolean,
	liftedIds: Set<String>,
): List<OverlayItem> {
	val items = ArrayList<OverlayItem>()
	val snapshot = input.snapshot
	val art = if (input.heatmap) 0.45f else 1f
	val standing = if (liftedIds.isEmpty()) input.tiles else input.tiles.filter { it.layerId !in liftedIds }
	if (input.showPage) {
		val baked = input.bakedPageImage
		if (liftedIds.isEmpty() && !input.hasPendingTiles && baked != null) {
			items += TextureQuad(
				ImageTexture(baked),
				0f, 0f, baked.width.toFloat(), -baked.height.toFloat(),
				alpha = art, nearest = nearest,
			)
		} else if (standing.isEmpty() && liftedIds.isEmpty() && input.fallbackPage != null) {
			val page = input.fallbackPage
			val corners = worldCorners(TileFrame(0f, 0f, page.width.toFloat(), page.height.toFloat(), 0f))
			items += TextureQuad(
				RasterTexture(page.width, page.height, page.rgba),
				corners[0], corners[1], corners[4], corners[5],
				alpha = art, nearest = nearest, clip = null, corners = corners,
			)
		} else {
			for (tile in standing) tilePixelsItem(input, nearest, tile, TileFrame.of(tile), art)?.let(items::add)
		}
	}
	if (input.heatmap) {
		for (tile in standing) {
			val argb = heatColor(TextureDensity.heat(snapshot.texelsPerCanvasUnit(tile))).copy(alpha = 0.55f).toArgb()
			items += FillBatch(argb, listOf(worldCorners(TileFrame.of(tile))))
		}
	}
	if (input.meshes != null) {
		for (tile in standing) if (tile.layerId !in input.selected) tileWiresItem(input, tile, TileFrame.of(tile), input.wireColor)?.let(items::add)
		for (tile in standing) if (tile.layerId in input.selected) tileWiresItem(input, tile, TileFrame.of(tile), input.accentColor)?.let(items::add)
	}
	return items
}

private fun appendLiftedAtlasItems(
	items: MutableList<OverlayItem>,
	input: AtlasSceneInput,
	nearest: Boolean,
	lifted: List<Pair<WorkspaceAtlasTile, TileFrame>>,
) {
	for ((tile, frame) in lifted) {
		if (input.showPage) tilePixelsItem(input, nearest, tile, frame, 1f)?.let(items::add)
		if (input.meshes != null) tileWiresItem(input, tile, frame, input.accentColor)?.let(items::add)
	}
}
