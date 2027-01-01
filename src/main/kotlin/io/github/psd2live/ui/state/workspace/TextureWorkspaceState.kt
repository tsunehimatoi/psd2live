/** Texture atlas workspace UI state, drag/pending tile models, snapshot wrapper, and density/placement helpers. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.Immutable
import io.github.psd2live.application.atlas.WorkspaceAtlasSnapshot
import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.application.atlas.WorkspaceImageFit
import io.github.psd2live.application.atlas.WorkspaceLayerTexture
import io.github.psd2live.application.atlas.WorkspaceTextureView
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * UI state of the texture workspace: which atlas page is shown, its overlays, the tile being dragged and the
 * outcome of the last texture command. Nothing here is project data; every change to textures goes through
 * `WorkspaceTexturePort.editTexture` and comes back as a new captured [TextureSnapshot].
 */
@Immutable
data class TextureWorkspaceState(
	val selectedPage: Int = 0,
	/** Tiles are tinted by how many atlas pixels they spend per canvas unit. */
	val heatmap: Boolean = false,
	val showOutlines: Boolean = true,
	/** The page's pixels are drawn; off, only the overlays show. */
	val showPage: Boolean = true,
	/** Each tile's meshes are drawn as a wireframe over their texels. */
	val showMeshes: Boolean = true,
	/** How "Arrange" lays tiles out: by the meshes' footprints (nesting) or by rectangles, all tiles or the selection. */
	val arrangeByMesh: Boolean = true,
	val arrangeSelectionOnly: Boolean = false,
	/** How "Replace image" lays an image of another aspect ratio on the layer, and whether it rebuilds the mesh. */
	val replaceFit: WorkspaceImageFit = WorkspaceImageFit.STRETCH,
	val replaceRebuildMesh: Boolean = false,
	/**
	 * Density ratios (layer id to factor) the atlas shows while the inspector's slider is dragged, before they are
	 * committed. A dragged tile or corner is the atlas view's own state and never comes here.
	 */
	val densityPreview: Map<String, Float> = emptyMap(),
	/**
	 * Tiles as queued texture edits leave them, by layer: the atlas shows each where its edit puts it from the
	 * moment a gesture finishes until that immediate-mode commit's version arrives, so no gesture waits for a rebuild.
	 */
	val pending: Map<String, PendingTile> = emptyMap(),
	/** Whether the collapsible bottom multi-page strip is expanded when multiple pages exist. */
	val showPageStrip: Boolean = true,
	/** When enabled, dropping a tile over an unlocked neighbor nudges colliding neighbors aside instead of refusing. */
	val localAvoidance: Boolean = false,
	/** Optimistic flag while a TakeOver command is in-flight; authoritative layout mode is [PSD2LiveState.atlas]. */
	val externalAtlasTakenOver: Boolean = false,
	/** Texture commands are queued or running; gestures go on and queue theirs behind them. */
	val busy: Boolean = false,
	/** Current operation progress in `0f..1f` while [busy], or null when idle. */
	val progress: Float? = null,
	/** Human-readable label of the running texture operation while [busy]. */
	val operationLabel: String? = null,
	/** Why the last texture command was refused, shown in the panel until the next command. */
	val error: String? = null,
	/** Bumped after each texture commit so views capture again even when nothing else they read changed. */
	val revision: Int = 0,
) {
	/** The tiles as the atlas shows them over the committed ones (optimistic pending edits only — zero secondary session). */
	val shown: Map<String, PendingTile> get() = pending

	/** Resets project-scoped atlas session state on project switch, open, or source import while keeping view toggles. */
	fun resetForProject(): TextureWorkspaceState = copy(
		selectedPage = 0,
		densityPreview = emptyMap(),
		pending = emptyMap(),
		externalAtlasTakenOver = false,
		busy = false,
		progress = null,
		operationLabel = null,
		error = null,
		revision = 0,
	)
}

/**
 * One or more tiles dragged on [page], in texture pixels. [layerId]/([x], [y]) is the primary dragged tile;
 * [placements] carries all dragged tiles together for multi-select drags. [targetPage] is non-null while
 * hovering a page thumbnail in the bottom strip for cross-page drop.
 */
@Immutable
data class TileDragDraft(
	val layerId: String,
	val page: Int,
	val x: Int,
	val y: Int,
	val collides: Boolean,
	val placements: Map<String, Pair<Int, Int>> = mapOf(layerId to (x to y)),
	val targetPage: Int? = null,
) {
	val layerIds: Set<String> get() = placements.keys
}

/**
 * A tile as a queued texture edit leaves it: on [page] at ([x], [y]), [width] x [height] texture pixels, at
 * [density] when the edit sets one. [token] names the queued edit; a later edit of the same layer replaces it.
 */
@Immutable
data class PendingTile(val page: Int, val x: Int, val y: Int, val width: Int, val height: Int, val density: Float?, val token: Long,
                       val rotation: Float = 0f)

/** [tile] where [pending] puts it, or as it is. */
internal fun WorkspaceAtlasTile.shownAs(pending: Map<String, PendingTile>): WorkspaceAtlasTile {
	val p = pending[layerId] ?: return this
	if (p.page == page && p.x == x && p.y == y && p.width == width && p.height == height && p.rotation == rotation &&
		(p.density == null || p.density == density)) return this
	val sameRot = AtlasIslandPlacement.normalizeAngleDeg(p.rotation) == AtlasIslandPlacement.normalizeAngleDeg(rotation)
	val factor = if (sameRot) {
		val sx = p.width.toFloat() / width.coerceAtLeast(1)
		val sy = p.height.toFloat() / height.coerceAtLeast(1)
		(sx + sy) * 0.5f
	} else if (p.density != null && density > 0f) {
		p.density / density
	} else 1f
	return copy(
		page = p.page,
		x = p.x,
		y = p.y,
		width = p.width,
		height = p.height,
		scaleX = scaleX * factor,
		scaleY = scaleY * factor,
		density = p.density ?: density,
		rotation = p.rotation,
		rotatedOffsetX = if (sameRot) rotatedOffsetX * factor else 0f,
		rotatedOffsetY = if (sameRot) rotatedOffsetY * factor else 0f,
	)
}

/** The tiles on [page] as the atlas shows them: committed, with queued edits applied. */
internal fun TextureSnapshot.shownTiles(page: Int, pending: Map<String, PendingTile>): List<WorkspaceAtlasTile> =
	if (pending.isEmpty()) tiles(page)
	else atlas.tiles.filter { layer(it.layerId)?.deleted == false }.map { it.shownAs(pending) }.filter { it.page == page }

/** One captured version of the textures and atlas, as the texture views read it. */
class TextureSnapshot(private val view: WorkspaceTextureView) {
	val projectId: String get() = view.projectId
	val state: String get() = view.state
	val revision: String get() = view.revision
	val atlas: WorkspaceAtlasSnapshot = view.atlas()
	val tilesByLayer: Map<String, WorkspaceAtlasTile> = atlas.tiles.associateBy { it.layerId }
	private val layers = ConcurrentHashMap<String, Result<WorkspaceLayerTexture>>()

	/** The layer's committed texture, or null when the id names no texture layer of this version. */
	fun layer(layerId: String): WorkspaceLayerTexture? =
		layers.getOrPut(layerId) { runCatching { view.layer(layerId) } }.getOrNull()

	/**
	 * The tiles on [page] the views show: those of current texture layers. A soft-deleted layer, or the placeholder a
	 * split part supersedes, is no art of the model even while a tile is packed for it.
	 */
	fun tiles(page: Int): List<WorkspaceAtlasTile> = atlas.tiles.filter { it.page == page && layer(it.layerId)?.deleted == false }

	/**
	 * Whether [tile], standing at ([x], [y]) at its size and turn, would meet any of [others] or leave the page: the
	 * rule the commit keeps tiles by ([io.github.psd2live.application.atlas.WorkspaceAtlasPlacements]), the same the
	 * atlas_check_placement query answers, so a spot the view allows is the spot that lands.
	 */
	internal fun collides(tile: WorkspaceAtlasTile, x: Int, y: Int, others: List<WorkspaceAtlasTile>): Boolean {
		val rules = io.github.psd2live.application.atlas.WorkspaceAtlasPlacements
		val moved = view.placed(tile.copy(x = x, y = y))
		val pageSpec = atlas.pages.getOrNull(tile.page) ?: atlas.pages.firstOrNull()
		val rawW = pageSpec?.width ?: atlas.config.pageSize
		val rawH = pageSpec?.height ?: atlas.config.pageSize
		val pageWidth = if (atlas.config.shrinkTailPage) maxOf(rawW, atlas.config.pageSize) else rawW
		val pageHeight = if (atlas.config.shrinkTailPage) maxOf(rawH, atlas.config.pageSize) else rawH
		if (rules.outside(moved, pageWidth, pageHeight, atlas.config.maxPages)) return true
		val committedSelf = tilesByLayer[tile.layerId]
		val selfUnchanged = committedSelf != null &&
			committedSelf.page == tile.page &&
			committedSelf.x == x &&
			committedSelf.y == y &&
			committedSelf.width == tile.width &&
			committedSelf.height == tile.height &&
			committedSelf.rotation == tile.rotation
		return others.any { other ->
			if (selfUnchanged && tilesByLayer[other.layerId] == other) false
			else rules.meet(moved, view.placed(other), atlas.config.safetyMarginPx)
		}
	}

	/** The raster [layerId]'s tile shows (at its tile size). */
	fun tileRaster(layerId: String): io.github.psd2live.document.art.LayerRaster? = view.tileRaster(layerId)

	/** Resident baked image of [page] when already decoded in memory (never forces lazy external PNG decode). */
	fun pageImage(page: Int): java.awt.image.BufferedImage? = view.pageImage(page)

	/** The page's canonical PNG; encoding a large page takes a while, so read it off the UI thread. */
	fun pagePng(page: Int): ByteArray = view.pagePng(page)

	/** Stable recipe/content key for [page] so thumbnails never rebuild on unrelated commits. */
	fun pageContentKey(page: Int): String = view.pageContentKey(page)

	/** Direct downsampled thumbnail of [page] without any PNG encode/decode round-trip. */
	fun pageThumbnail(page: Int, targetPx: Int = 64): io.github.psd2live.document.art.LayerRaster? =
		view.pageThumbnail(page, targetPx)

	/** Whether [atlas] is the atlas this version packs, so its page images can be shown as they are. */
	fun matches(atlas: io.github.psd2live.core.PackedAtlas?): Boolean = view.matchesAtlas(atlas)

	/**
	 * The texture layer a selection id stands for: selections hold layer ids, but some views select a mesh by its
	 * drawable id, and derived meshes share their source layer's tile.
	 */
	fun textureLayerId(selectionId: String, preview: RigPreviewModel?): String? {
		if (selectionId in tilesByLayer) return selectionId
		preview?.rig?.layerIdByDrawableId?.get(selectionId)?.let { if (it in tilesByLayer || layer(it) != null) return it }
		return selectionId.takeIf { layer(it) != null }
	}

	/** Atlas texture pixels per canvas unit of [tile]: its scale times the layer's raster pixels per canvas unit. */
	fun texelsPerCanvasUnit(tile: WorkspaceAtlasTile): Float {
		val layer = layer(tile.layerId) ?: return tile.scaleX
		return ((tile.scaleX * layer.nativeDensityX + tile.scaleY * layer.nativeDensityY) / 2f)
	}
}

/** Density helpers shared by the atlas heatmap, its legend and the inspector slider. */
object TextureDensity {
	const val MIN = 1f / 64f
	const val MAX = 16f
	/** The heatmap's range in powers of two around one texel per canvas unit. */
	const val HEAT_STOPS = 2f

	fun log2(value: Float): Float = (ln(value.toDouble()) / ln(2.0)).toFloat()
	fun pow2(exponent: Float): Float = 2.0.pow(exponent.toDouble()).toFloat()

	/** -1..1: -1 at a quarter texel per canvas unit or less, 0 at one, 1 at four or more. */
	fun heat(texelsPerUnit: Float): Float =
		if (!(texelsPerUnit > 0f)) -1f else (log2(texelsPerUnit) / HEAT_STOPS).coerceIn(-1f, 1f)

	/** A density rounded for display: two decimals below 10, one above. */
	fun format(value: Float): String = if (value >= 10f) "%.1f".format(value) else "%.2f".format(value)

	/** [value] within MIN..MAX; densities are continuous, so a drag or the slider follows the pointer without steps. */
	fun clamp(value: Float): Float = if (!(value > 0f)) MIN else value.coerceIn(MIN, MAX)

	/**
	 * The density a corner drag asks for: [current] scaled by how far the pointer is from the tile's opposite
	 * corner, [distance], against that corner's own distance, [startDistance].
	 */
	fun dragged(current: Float, startDistance: Float, distance: Float): Float =
		if (!(startDistance > 0f)) current else clamp(current * (distance / startDistance).coerceAtLeast(1e-3f))
}

/**
 * Where a tile dragged to ([x], [y]) lands: kept inside the page using its post-rotation AABB
 * `[x..x+width, y..y+height]` and checked for collisions against standing tiles.
 */
internal fun placeDraggedTile(
	tile: WorkspaceAtlasTile,
	x: Float,
	y: Float,
	pageWidth: Int,
	pageHeight: Int,
	collides: (Int, Int) -> Boolean,
): TileDragDraft {
	val maxX = (pageWidth - tile.width).coerceAtLeast(0).toFloat()
	val maxY = (pageHeight - tile.height).coerceAtLeast(0).toFloat()
	val ix = Math.round(x.coerceIn(0f, maxX))
	val iy = Math.round(y.coerceIn(0f, maxY))
	return TileDragDraft(tile.layerId, tile.page, ix, iy, collides(ix, iy))
}

/**
 * Multi-select tile drag: shifts [tiles] together by ([dx], [dy]), clamping the shared delta so every
 * tile's post-rotation AABB stays inside `[0..pageWidth, 0..pageHeight]`.
 */
internal fun placeDraggedTiles(
	primary: WorkspaceAtlasTile,
	tiles: List<WorkspaceAtlasTile>,
	dx: Float,
	dy: Float,
	pageWidth: Int,
	pageHeight: Int,
	collides: (Map<String, Pair<Int, Int>>) -> Boolean,
): TileDragDraft {
	if (tiles.size <= 1) {
		val single = tiles.firstOrNull() ?: primary
		return placeDraggedTile(single, single.x + dx, single.y + dy, pageWidth, pageHeight) { ix, iy ->
			collides(mapOf(single.layerId to (ix to iy)))
		}
	}
	var minDx = Float.NEGATIVE_INFINITY
	var maxDx = Float.POSITIVE_INFINITY
	var minDy = Float.NEGATIVE_INFINITY
	var maxDy = Float.POSITIVE_INFINITY
	for (tile in tiles) {
		minDx = max(minDx, -tile.x.toFloat())
		maxDx = min(maxDx, (pageWidth - tile.x - tile.width).toFloat())
		minDy = max(minDy, -tile.y.toFloat())
		maxDy = min(maxDy, (pageHeight - tile.y - tile.height).toFloat())
	}
	val clampedDx = if (minDx <= maxDx) dx.coerceIn(minDx, maxDx) else 0f
	val clampedDy = if (minDy <= maxDy) dy.coerceIn(minDy, maxDy) else 0f
	val placements = LinkedHashMap<String, Pair<Int, Int>>(tiles.size)
	for (tile in tiles) {
		placements[tile.layerId] = Math.round(tile.x + clampedDx) to Math.round(tile.y + clampedDy)
	}
	val primaryPos = placements[primary.layerId] ?: (primary.x to primary.y)
	return TileDragDraft(
		layerId = primary.layerId,
		page = primary.page,
		x = primaryPos.first,
		y = primaryPos.second,
		collides = collides(placements),
		placements = placements,
	)
}

/** True when [tile] appears compressed/folded as a uniform solid or empty stub under uniform-region compression. */
internal fun isFoldedAtlasTile(snapshot: TextureSnapshot, tile: WorkspaceAtlasTile): Boolean {
	if (!snapshot.atlas.config.compressUniformRegions) return false
	val maxFoldedSpan = max(2, 1 + 2 * snapshot.atlas.config.safetyMarginPx)
	if (tile.width > maxFoldedSpan || tile.height > maxFoldedSpan) return false
	val layer = snapshot.layer(tile.layerId) ?: return false
	return layer.rasterWidth >= maxFoldedSpan * 2 || layer.rasterHeight >= maxFoldedSpan * 2
}

/** Whether the current project uses an unmodified imported external atlas (CMO3) not yet taken over by layout management. */
internal fun PSD2LiveState.isExternalAtlasReadOnly(): Boolean =
	!(textureWorkspace.externalAtlasTakenOver && textureWorkspace.busy) &&
		atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL &&
		atlas.overrides.isEmpty()
