/** Immediate-mode controller for atlas packing, tile placement, page management, and texture edits. */
package io.github.psd2live.ui.state

import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.WorkspaceExecution
import io.github.psd2live.application.WorkspaceJobContext
import io.github.psd2live.application.atlas.WorkspaceImageFit
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureImage
import io.github.psd2live.application.WorkspaceTexturePort
import io.github.psd2live.application.atlas.WorkspaceTextureResult
import io.github.psd2live.application.atlas.WorkspaceTileCollision
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.normalizedRotation
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MutationAuthor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * Immediate-Mode atlas & texture workspace controller extracted from [PSD2LiveViewModel].
 * Every tile drag, scale, turn, page move, and budget change commits directly to the single
 * authoritative workspace history without an intermediate blocking edit session.
 */
internal class AtlasWorkspaceController(private val vm: PSD2LiveViewModel) {

	private var textureSnapshotCache: TextureSnapshot? = null

	private sealed interface TextureJob {
		class Edits(val edits: List<WorkspaceTextureEdit>) : TextureJob
		class Batch(val summary: String, val operations: List<WorkspaceDocumentOperation>) : TextureJob
	}

	private class QueuedTextureJob(val token: Long, val job: TextureJob, val tiles: Set<String>)

	private val textureJobs = Channel<QueuedTextureJob>(Channel.UNLIMITED)
	private val textureTokens = AtomicLong()
	private val queueLock = Any()
	private val pendingTokens = LinkedHashSet<Long>()
	private var activeToken: Long = 0L
	private var cancelledThroughToken: Long = 0L
	private var textureWorker: Job? = null
	@Volatile private var activeTextureJob: Job? = null
	@Volatile private var lastRegisteredProjectId: String? = null

	companion object {
		private val activeOperationLabels = ConcurrentHashMap<String, String>()

		internal fun activeOperationLabel(projectId: String?): String? =
			projectId?.let(activeOperationLabels::get)
	}

	private fun syncActiveOperationLabel(label: String?) {
		val pid = vm._state.value.projectId ?: vm.workspaceBackend?.snapshot()?.projectId
		val previousPid = lastRegisteredProjectId
		if (previousPid != null && previousPid != pid) {
			activeOperationLabels.remove(previousPid)
		}
		lastRegisteredProjectId = pid
		if (pid != null) {
			if (label.isNullOrBlank()) activeOperationLabels.remove(pid)
			else activeOperationLabels[pid] = label
		}
	}

	internal val pendingJobCountForTest: Int
		get() = synchronized(queueLock) { pendingTokens.size }

	fun clearCache() {
		textureSnapshotCache = null
	}

	fun resetOnProjectSwitch() {
		val jobToCancel: Job?
		synchronized(queueLock) {
			val mark = textureTokens.get()
			if (mark > cancelledThroughToken) cancelledThroughToken = mark
			jobToCancel = activeTextureJob
			while (true) {
				val drained = textureJobs.tryReceive().getOrNull() ?: break
				pendingTokens.remove(drained.token)
			}
		}
		jobToCancel?.cancel(CancellationException("Project switched"))
		syncActiveOperationLabel(null)
		clearCache()
	}

	fun close() {
		val jobToCancel: Job?
		synchronized(queueLock) {
			val mark = textureTokens.get()
			if (mark > cancelledThroughToken) cancelledThroughToken = mark
			jobToCancel = activeTextureJob
			activeTextureJob = null
			activeToken = 0L
			pendingTokens.clear()
		}
		jobToCancel?.cancel()
		textureWorker?.cancel()
		textureWorker = null
		textureJobs.close()
		syncActiveOperationLabel(null)
		textureSnapshotCache = null
	}

	fun textureSnapshot(): TextureSnapshot? {
		val backend = vm.workspaceBackend ?: return null
		val view = try { backend.captureTextures() } catch (_: Exception) { return null }
		textureSnapshotCache?.takeIf { it.projectId == view.projectId && it.state == view.state }?.let { return it }
		return try { TextureSnapshot(view).also { textureSnapshotCache = it } } catch (_: Exception) { null }
	}

	internal inline fun updateTextureWorkspace(crossinline transform: (TextureWorkspaceState) -> TextureWorkspaceState) {
		vm.mutateState { it.copy(textureWorkspace = transform(it.textureWorkspace)) }
	}

	fun setTexturePage(page: Int) = updateTextureWorkspace { it.copy(selectedPage = page.coerceAtLeast(0)) }
	fun setTextureHeatmap(on: Boolean) = updateTextureWorkspace { it.copy(heatmap = on) }
	fun setTextureOutlines(on: Boolean) = updateTextureWorkspace { it.copy(showOutlines = on) }
	fun setTextureShowPage(on: Boolean) = updateTextureWorkspace { it.copy(showPage = on) }
	fun setTextureShowMeshes(on: Boolean) = updateTextureWorkspace { it.copy(showMeshes = on) }
	fun setTextureShowPageStrip(on: Boolean) = updateTextureWorkspace { it.copy(showPageStrip = on) }
	fun setTextureLocalAvoidance(on: Boolean) = updateTextureWorkspace { it.copy(localAvoidance = on) }
	fun setTextureArrangeOptions(byMesh: Boolean, selectionOnly: Boolean) =
		updateTextureWorkspace { it.copy(arrangeByMesh = byMesh, arrangeSelectionOnly = selectionOnly) }
	fun setTextureReplaceOptions(fit: WorkspaceImageFit, rebuildMesh: Boolean) =
		updateTextureWorkspace { it.copy(replaceFit = fit, replaceRebuildMesh = rebuildMesh) }
	fun clearTextureError() = updateTextureWorkspace { it.copy(error = null) }

	/**
	 * Cancels any running or queued atlas packing / layout operation without clobbering ownership
	 * of `canvasEditBusy` or newer jobs queued while an active job unwinds.
	 */
	fun cancelTextureOperation() {
		val cancelMark: Long
		val jobToCancel: Job?
		val hasRunningJob: Boolean
		val remaining: Boolean
		synchronized(queueLock) {
			cancelMark = textureTokens.get()
			if (cancelMark > cancelledThroughToken) cancelledThroughToken = cancelMark
			jobToCancel = activeTextureJob
			while (true) {
				val drained = textureJobs.tryReceive().getOrNull() ?: break
				pendingTokens.remove(drained.token)
			}
			hasRunningJob = jobToCancel != null && activeToken != 0L
			remaining = pendingTokens.isNotEmpty()
		}
		jobToCancel?.cancel(CancellationException("Texture operation cancelled by user"))
		vm.mutateState { s ->
			val stillActive = hasRunningJob || remaining
			val nextLabel = if (stillActive) s.textureWorkspace.operationLabel else null
			syncActiveOperationLabel(nextLabel)
			s.copy(
				statusText = tr("texture.atlas.cancelled"),
				textureWorkspace = s.textureWorkspace.copy(
					busy = stillActive,
					progress = if (stillActive) s.textureWorkspace.progress else null,
					operationLabel = nextLabel,
					externalAtlasTakenOver = false,
					pending = s.textureWorkspace.pending.filterValues { tile -> tile.token > cancelMark },
				),
			)
		}
	}

	/**
	 * Transitions an imported read-only external atlas into a managed layout (manual mode, preserving current tiles)
	 * ready for immediate-mode editing or repacking.
	 */
	fun takeOverExternalAtlas(snapshot: TextureSnapshot) {
		updateTextureWorkspace { it.copy(externalAtlasTakenOver = true, error = null) }
		queueTextureEdits(
			edits = listOf(WorkspaceTextureEdit.TakeOver(auto = false)),
			label = tr("texture.atlas.takingOver"),
		)
	}

	fun draggedTextureTile(snapshot: TextureSnapshot, layerId: String, x: Float, y: Float): TileDragDraft? {
		val shown = vm._state.value.textureWorkspace.shown
		val tile = snapshot.tilesByLayer[layerId]?.shownAs(shown) ?: return null
		val page = snapshot.atlas.pages.getOrNull(tile.page) ?: return null
		val others = snapshot.shownTiles(tile.page, shown).filter { it.layerId != layerId }
		return placeDraggedTile(tile, x, y, page.width, page.height) { ix, iy ->
			snapshot.collides(tile.copy(x = ix, y = iy), ix, iy, others)
		}
	}

	/** Computes a multi-select tile drag draft shifting all [layerIds] on [primaryLayerId]'s page together by ([dx], [dy]). */
	fun draggedTextureTiles(
		snapshot: TextureSnapshot,
		primaryLayerId: String,
		layerIds: Collection<String>,
		dx: Float,
		dy: Float,
	): TileDragDraft? {
		val shown = vm._state.value.textureWorkspace.shown
		val primary = snapshot.tilesByLayer[primaryLayerId]?.shownAs(shown) ?: return null
		val page = snapshot.atlas.pages.getOrNull(primary.page) ?: return null
		val movingIds = (layerIds + primaryLayerId).distinct()
		val moving = movingIds.mapNotNull { snapshot.tilesByLayer[it]?.shownAs(shown) }.filter { it.page == primary.page }
		val movingSet = moving.mapTo(HashSet()) { it.layerId }
		val standing = snapshot.shownTiles(primary.page, shown).filter { it.layerId !in movingSet }
		return placeDraggedTiles(primary, moving, dx, dy, page.width, page.height) { placements ->
			moving.any { tile ->
				val (ix, iy) = placements[tile.layerId] ?: (tile.x to tile.y)
				snapshot.collides(tile.copy(x = ix, y = iy), ix, iy, standing)
			}
		}
	}

	fun texturePlacementCollides(snapshot: TextureSnapshot, placed: Map<String, WorkspaceAtlasTile>): Boolean {
		val overlay = vm._state.value.textureWorkspace.shown
		val pages = placed.values.mapTo(HashSet()) { it.page }
		val shown = pages.flatMap { page -> snapshot.shownTiles(page, overlay) }.map { placed[it.layerId] ?: it }
		val adaptive = snapshot.atlas.config.shrinkTailPage
		val maxDim = snapshot.atlas.config.pageSize
		return placed.values.any { tile ->
			val page = snapshot.atlas.pages.getOrNull(tile.page)
			val limitW = if (page == null) 0 else if (adaptive) maxOf(page.width, maxDim) else page.width
			val limitH = if (page == null) 0 else if (adaptive) maxOf(page.height, maxDim) else page.height
			page == null || tile.x < 0 || tile.y < 0 || tile.x + tile.width > limitW || tile.y + tile.height > limitH ||
				snapshot.collides(tile, tile.x, tile.y, shown)
		}
	}

	/**
	 * Immediately commits [placed] (positions, turns, pages, densities) as one atomic undoable batch
	 * while displaying optimistic [PendingTile] state until the rebuild lands. Refused without modifying
	 * state if any grown/moved/rotated tile collides with another mesh or leaves the page.
	 */
	fun placeTextureTiles(
		snapshot: TextureSnapshot,
		placed: Map<String, WorkspaceAtlasTile>,
		refusal: String = "texture.scale.collides",
	): Boolean {
		if (placed.isEmpty()) return false
		val overlay = vm._state.value.textureWorkspace.shown
		val changed = placed.filter { (id, tile) ->
			val shown = snapshot.tilesByLayer[id]?.shownAs(overlay)
			shown == null || tile.x != shown.x || tile.y != shown.y || tile.page != shown.page ||
				tile.rotation != shown.rotation || tile.width > shown.width || tile.height > shown.height
		}
		if (changed.isNotEmpty() && texturePlacementCollides(snapshot, changed)) {
			updateTextureWorkspace { it.copy(error = tr(refusal)) }
			return false
		}
		val normalized = placed.mapValues { (_, tile) ->
			tile.copy(rotation = normalizedRotation(tile.rotation))
		}
		val densities = normalized.filter { (id, tile) ->
			val committedDensity = snapshot.layer(id)?.override?.density ?: 1f
			val pendingTile = overlay[id]
			tile.density != committedDensity || (pendingTile != null && pendingTile.density != committedDensity)
		}.entries.groupBy({ it.value.density.takeUnless { d -> d == 1f } }, { it.key })

		val pins = normalized.filter { (id, tile) ->
			val committed = snapshot.tilesByLayer[id] ?: return@filter false
			val pendingTile = overlay[id]
			val differsFromCommitted = tile.page != committed.page || tile.x != committed.x || tile.y != committed.y || tile.rotation != committed.rotation
			val overridesPending = pendingTile != null &&
				(pendingTile.page != committed.page || pendingTile.x != committed.x || pendingTile.y != committed.y || pendingTile.rotation != committed.rotation)
			differsFromCommitted || overridesPending
		}

		val operations = densities.map { (density, ids) ->
			WorkspaceDocumentOperation(
				"layer_set_pixel_density",
				buildJsonObject {
					put("layer_ids", JsonArray(ids.sorted().map { JsonPrimitive(it) }))
					put("density", density?.let { JsonPrimitive(it) } ?: JsonNull)
				},
			)
		} + pins.map { (id, tile) ->
			WorkspaceDocumentOperation(
				"atlas_set_tile",
				buildJsonObject {
					put("layer_id", JsonPrimitive(id))
					put(
						"pin",
						buildJsonObject {
							put("page", JsonPrimitive(tile.page))
							put("x", JsonPrimitive(tile.x))
							put("y", JsonPrimitive(tile.y))
							if (tile.rotation != 0f) put("rotation", JsonPrimitive(tile.rotation))
						},
					)
				},
			)
		}
		updateTextureWorkspace { it.copy(error = null) }
		if (operations.isEmpty()) return true
		queueTextureJob(TextureJob.Batch(tr("texture.session.summary", normalized.size), operations)) { token ->
			normalized.mapValues { (_, tile) ->
				PendingTile(tile.page, tile.x, tile.y, tile.width, tile.height, tile.density, token, tile.rotation)
			}
		}
		return true
	}

	fun moveTextureTile(snapshot: TextureSnapshot, draft: TileDragDraft): Boolean {
		val targetPage = draft.targetPage
		if (targetPage != null && targetPage != draft.page) {
			val moved = moveTextureTilesToPage(snapshot, draft.placements.keys.toList(), targetPage)
			if (moved) setTexturePage(targetPage)
			return moved
		}
		val shown = vm._state.value.textureWorkspace.shown
		val movedTiles = LinkedHashMap<String, WorkspaceAtlasTile>()
		var anyMoved = false
		for ((id, pos) in draft.placements) {
			val tile = snapshot.tilesByLayer[id]?.shownAs(shown) ?: continue
			if (tile.x != pos.first || tile.y != pos.second || tile.page != draft.page) anyMoved = true
			movedTiles[id] = tile.copy(page = draft.page, x = pos.first, y = pos.second)
		}
		if (!anyMoved || movedTiles.isEmpty()) return false
		if (draft.collides) {
			if (vm._state.value.textureWorkspace.localAvoidance) {
				val resolved = resolveLocalCollisionAvoidance(snapshot, draft.page, movedTiles)
				if (resolved != null) {
					return placeTextureTiles(snapshot, resolved, "texture.drag.collides")
				}
			}
			updateTextureWorkspace { it.copy(error = tr("texture.drag.collides")) }
			return false
		}
		return placeTextureTiles(snapshot, movedTiles, "texture.drag.collides")
	}

	/**
	 * Attempts to nudge colliding unlocked standing tiles on [page] to the nearest collision-free positions
	 * so [movedTiles] can drop cleanly without disturbing the rest of the layout. Returns null if any colliding
	 * neighbor is locked or no free slot fits on the page.
	 */
	private fun resolveLocalCollisionAvoidance(
		snapshot: TextureSnapshot,
		page: Int,
		movedTiles: Map<String, WorkspaceAtlasTile>,
	): Map<String, WorkspaceAtlasTile>? {
		val pageInfo = snapshot.atlas.pages.getOrNull(page) ?: return null
		val overlay = vm._state.value.textureWorkspace.shown
		val padding = snapshot.atlas.config.safetyMarginPx
		val fixed = ArrayList<WorkspaceAtlasTile>(movedTiles.values)
		val standing = snapshot.shownTiles(page, overlay).filter { it.layerId !in movedTiles }
		val colliding = ArrayList<WorkspaceAtlasTile>()
		val untouched = ArrayList<WorkspaceAtlasTile>()
		for (tile in standing) {
			val hitsMoved = fixed.any { moved -> snapshot.collides(tile, tile.x, tile.y, listOf(moved)) }
			if (hitsMoved) {
				if (tile.locked) return null
				colliding += tile
			} else {
				untouched += tile
			}
		}
		if (colliding.isEmpty()) return movedTiles
		val occupied = ArrayList<WorkspaceAtlasTile>(fixed.size + untouched.size + colliding.size).apply {
			addAll(fixed)
			addAll(untouched)
		}
		val result = LinkedHashMap<String, WorkspaceAtlasTile>(movedTiles)
		fun box(t: WorkspaceAtlasTile) =
			floatArrayOf(t.x.toFloat(), t.y.toFloat(), (t.x + t.width).toFloat(), (t.y + t.height).toFloat())
		for (neighbor in colliding) {
			val maxX = (pageInfo.width - neighbor.width).coerceAtLeast(0)
			val maxY = (pageInfo.height - neighbor.height).coerceAtLeast(0)
			val edges = occupied.map(::box)
			val candidateXs = LinkedHashSet<Int>().apply {
				add(neighbor.x.coerceIn(0, maxX))
				add(0)
				for (e in edges) {
					add(ceil(e[2] + padding).toInt().coerceIn(0, maxX))
					add((kotlin.math.floor(e[0] - padding - neighbor.width).toInt()).coerceIn(0, maxX))
				}
			}
			val candidateYs = LinkedHashSet<Int>().apply {
				add(neighbor.y.coerceIn(0, maxY))
				add(0)
				for (e in edges) {
					add(ceil(e[3] + padding).toInt().coerceIn(0, maxY))
					add((kotlin.math.floor(e[1] - padding - neighbor.height).toInt()).coerceIn(0, maxY))
				}
			}
			var bestSpot: Pair<Int, Int>? = null
			var bestDist = Long.MAX_VALUE
			for (cy in candidateYs) {
				for (cx in candidateXs) {
					val dx = (cx - neighbor.x).toLong()
					val dy = (cy - neighbor.y).toLong()
					val dist = dx * dx + dy * dy
					if (dist >= bestDist) continue
					if (!snapshot.collides(neighbor.copy(x = cx, y = cy), cx, cy, occupied)) {
						bestDist = dist
						bestSpot = cx to cy
					}
				}
			}
			val spot = bestSpot ?: return null
			val nudged = neighbor.copy(x = spot.first, y = spot.second)
			result[neighbor.layerId] = nudged
			occupied += nudged
		}
		return result
	}

	/** Adds capacity for one more atlas page (raising `maxPages` by 1 up to 64). */
	fun addAtlasPage(snapshot: TextureSnapshot) {
		val current = snapshot.atlas.config.maxPages
		if (current >= 64) return
		setAtlasConfig(snapshot, maxPages = current + 1)
	}

	/** Removes the last page by shrinking `maxPages` down to `(pages.size - 1).coerceAtLeast(1)`. */
	fun removeAtlasPage(snapshot: TextureSnapshot) {
		val currentMax = snapshot.atlas.config.maxPages
		val target = (minOf(currentMax, snapshot.atlas.pages.size) - 1).coerceAtLeast(1)
		if (target >= currentMax) return
		setAtlasConfig(snapshot, maxPages = target)
	}

	/** Repacks only the tiles currently placed on [pageIndex]. */
	fun repackAtlasPage(snapshot: TextureSnapshot, pageIndex: Int) {
		val pageTileIds = snapshot.tiles(pageIndex).map { it.layerId }
		if (pageTileIds.isEmpty()) return
		queueTextureEdits(
			edits = listOf(WorkspaceTextureEdit.Pack(vm._state.value.textureWorkspace.arrangeByMesh, pageTileIds)),
			label = tr("texture.atlas.repackingPage", pageIndex + 1),
		)
	}

	fun rotateTextureTile(snapshot: TextureSnapshot, layerId: String, degrees: Float): Boolean =
		turnTextureTiles(snapshot, listOf(layerId)) { degrees }

	fun turnTextureTiles(snapshot: TextureSnapshot, layerIds: List<String>, turn: (Float) -> Float): Boolean {
		val overlay = vm._state.value.textureWorkspace.shown
		val placed = layerIds.mapNotNull { id ->
			val tile = snapshot.tilesByLayer[id]?.shownAs(overlay) ?: return@mapNotNull null
			val turned = normalizedRotation(turn(tile.rotation))
			if (turned == tile.rotation) return@mapNotNull null
			val (newW, newH) = tile.rotatedAabbSize(turned)
			val pageInfo = snapshot.atlas.pages.getOrNull(tile.page)
			val adaptive = snapshot.atlas.config.shrinkTailPage
			val limitW = if (adaptive) maxOf(pageInfo?.width ?: 0, snapshot.atlas.config.pageSize) else (pageInfo?.width ?: snapshot.atlas.config.pageSize)
			val limitH = if (adaptive) maxOf(pageInfo?.height ?: 0, snapshot.atlas.config.pageSize) else (pageInfo?.height ?: snapshot.atlas.config.pageSize)
			val maxX = (limitW - newW).coerceAtLeast(0)
			val maxY = (limitH - newH).coerceAtLeast(0)
			val nextX = Math.round(tile.x + tile.width / 2f - newW / 2f).coerceIn(0, maxX)
			val nextY = Math.round(tile.y + tile.height / 2f - newH / 2f).coerceIn(0, maxY)
			id to tile.copy(x = nextX, y = nextY, width = newW, height = newH, rotation = turned, rotatedOffsetX = 0f, rotatedOffsetY = 0f)
		}.toMap()
		return placeTextureTiles(snapshot, placed, "texture.rotate.collides")
	}

	fun moveTextureTilesToPage(snapshot: TextureSnapshot, layerIds: List<String>, page: Int): Boolean {
		if (page !in snapshot.atlas.pages.indices) return false
		val overlay = vm._state.value.textureWorkspace.shown
		val moving = layerIds.mapNotNull { snapshot.tilesByLayer[it]?.shownAs(overlay) }.filter { it.page != page }
		if (moving.isEmpty()) return false
		val size = snapshot.atlas.pages[page]
		val limitW = if (snapshot.atlas.config.shrinkTailPage) maxOf(size.width, snapshot.atlas.config.pageSize) else size.width
		val limitH = if (snapshot.atlas.config.shrinkTailPage) maxOf(size.height, snapshot.atlas.config.pageSize) else size.height
		val padding = snapshot.atlas.config.safetyMarginPx
		val standing = snapshot.shownTiles(page, overlay).filter { tile -> moving.none { it.layerId == tile.layerId } }.toMutableList()
		val placed = LinkedHashMap<String, WorkspaceAtlasTile>()
		for (tile in moving.sortedByDescending { it.width.toLong() * it.height }) {
			val xs = (listOf(0) + standing.map { it.x + it.width + padding }).distinct().sorted()
			val ys = (listOf(0) + standing.map { it.y + it.height + padding }).distinct().sorted()
			val spot = ys.asSequence().flatMap { y -> xs.asSequence().map { x -> x to y } }
				.filter { (x, y) -> x + tile.width <= limitW && y + tile.height <= limitH }
				.firstOrNull { (x, y) -> !snapshot.collides(tile.copy(page = page, x = x, y = y), x, y, standing) }
			if (spot == null) {
				updateTextureWorkspace { it.copy(error = tr("texture.page.full", page + 1)) }
				return false
			}
			val moved = tile.copy(page = page, x = spot.first, y = spot.second)
			placed[tile.layerId] = moved
			standing += moved
		}
		return placeTextureTiles(snapshot, placed, "texture.drag.collides")
	}

	fun previewTextureDensity(factors: Map<String, Float>) {
		if (vm._state.value.textureWorkspace.densityPreview != factors) {
			updateTextureWorkspace { it.copy(densityPreview = factors) }
		}
	}

	fun shownTextureDensity(snapshot: TextureSnapshot, layerId: String): Float =
		vm._state.value.textureWorkspace.shown[layerId]?.density ?: snapshot.layer(layerId)?.override?.density ?: 1f

	private fun placeDensities(
		snapshot: TextureSnapshot,
		densities: Map<String, Float?>,
		origins: Map<String, Pair<Int, Int>> = emptyMap(),
	): Boolean {
		val overlay = vm._state.value.textureWorkspace.shown
		val placed = densities.mapNotNull { (id, density) ->
			val committed = snapshot.tilesByLayer[id] ?: return@mapNotNull null
			val shown = committed.shownAs(overlay)
			val ratio = (density ?: 1f) / (snapshot.layer(id)?.override?.density ?: 1f)
			val (x, y) = origins[id] ?: (shown.x to shown.y)
			val (nextW, nextH) = committed.rotatedAabbSize(shown.rotation, ratio)
			id to shown.copy(
				x = x,
				y = y,
				width = nextW,
				height = nextH,
				density = density ?: 1f,
			)
		}.toMap()
		return placeTextureTiles(snapshot, placed)
	}

	fun setTextureDensity(snapshot: TextureSnapshot, layerIds: List<String>, density: Float?) {
		if (layerIds.isEmpty()) return
		placeDensities(snapshot, layerIds.associateWith { density })
		previewTextureDensity(emptyMap())
	}

	fun scaleTextureDensity(
		snapshot: TextureSnapshot,
		layerIds: List<String>,
		factor: Float,
		origins: Map<String, Pair<Int, Int>> = emptyMap(),
	) {
		if (layerIds.isEmpty() || !(factor > 0f) || factor == 1f) return
		val densities = layerIds.associateWith { id ->
			val shown = shownTextureDensity(snapshot, id)
			TextureDensity.clamp(shown * factor).takeIf { it != shown }
		}.filterValues { it != null }.mapValues { (_, density) -> density!!.takeUnless { it == 1f } }
		placeDensities(snapshot, densities, origins)
	}

	fun discardUncommittedTextureEdits() = updateTextureWorkspace {
		it.copy(pending = emptyMap(), densityPreview = emptyMap(), error = null)
	}

	fun setTextureLock(snapshot: TextureSnapshot, layerIds: List<String>, lock: Boolean) {
		if (layerIds.isEmpty()) return
		val groups = layerIds.groupBy { snapshot.layer(it)?.override?.density }
		queueTextureEdits(groups.map { (density, ids) -> WorkspaceTextureEdit.SetPixelDensity(ids, density, lock) })
	}

	fun setLayerCanvasRect(snapshot: TextureSnapshot, layerId: String, rect: LayerCanvasRect) =
		queueTextureEdits(listOf(WorkspaceTextureEdit.SetCanvasRect(layerId, rect)))

	fun replaceLayerImage(snapshot: TextureSnapshot, layerId: String, file: File) {
		val options = vm._state.value.textureWorkspace
		queueTextureEdits(
			listOf(
				WorkspaceTextureEdit.ReplaceImage(
					layerId,
					WorkspaceTextureImage.File(file.toPath().toAbsolutePath()),
					options.replaceFit,
					options.replaceRebuildMesh,
				),
			),
		)
	}

	fun setAtlasConfig(
		snapshot: TextureSnapshot,
		pageSize: Int? = null,
		maxPages: Int? = null,
		padding: Int? = null,
		bleedEdgeColors: Boolean? = null,
		rotationMode: AtlasRotationMode? = null,
		compressUniformRegions: Boolean? = null,
		allowHollowNesting: Boolean? = null,
		shrinkTailPage: Boolean? = null,
	) {
		val current = snapshot.atlas.config
		if (
			(pageSize ?: current.pageSize) == current.pageSize &&
			(maxPages ?: current.maxPages) == current.maxPages &&
			(padding ?: current.safetyMarginPx) == current.safetyMarginPx &&
			(bleedEdgeColors ?: current.bleedEdgeColors) == current.bleedEdgeColors &&
			(rotationMode ?: current.rotationMode) == current.rotationMode &&
			(compressUniformRegions ?: current.compressUniformRegions) == current.compressUniformRegions &&
			(allowHollowNesting ?: current.allowHollowNesting) == current.allowHollowNesting &&
			(shrinkTailPage ?: current.shrinkTailPage) == current.shrinkTailPage
		) return
		queueTextureEdits(
			listOf(
				WorkspaceTextureEdit.SetBudget(
					pageSize = pageSize,
					maxPages = maxPages,
					padding = padding,
					bleedEdgeColors = bleedEdgeColors,
					rotationMode = rotationMode,
					compressUniformRegions = compressUniformRegions,
					allowHollowNesting = allowHollowNesting,
					shrinkTailPage = shrinkTailPage,
				),
			),
		)
	}

	fun arrangeAtlas(
		snapshot: TextureSnapshot,
		selection: List<String> = emptyList(),
		onlySelection: Boolean = vm._state.value.textureWorkspace.arrangeSelectionOnly,
	) {
		val options = vm._state.value.textureWorkspace
		val only = selection.filter { it in snapshot.tilesByLayer }.takeIf { onlySelection && it.isNotEmpty() }
		queueTextureEdits(listOf(WorkspaceTextureEdit.Pack(options.arrangeByMesh, only)))
	}

	fun setAtlasAuto(snapshot: TextureSnapshot, auto: Boolean) {
		if (snapshot.atlas.auto == auto) return
		queueTextureEdits(listOf(WorkspaceTextureEdit.SetBudget(auto = auto)))
	}

	fun resetAtlasConfig(snapshot: TextureSnapshot) {
		val defaults = AtlasPackConfig()
		setAtlasConfig(
			snapshot = snapshot,
			pageSize = defaults.pageSize,
			maxPages = defaults.maxPages,
			padding = defaults.safetyMarginPx,
			bleedEdgeColors = defaults.bleedEdgeColors,
			rotationMode = defaults.rotationMode,
			compressUniformRegions = defaults.compressUniformRegions,
			allowHollowNesting = defaults.allowHollowNesting,
			shrinkTailPage = defaults.shrinkTailPage,
		)
	}

	internal fun queueTextureEdits(edits: List<WorkspaceTextureEdit>, label: String? = null) {
		if (edits.isNotEmpty()) queueTextureJob(TextureJob.Edits(edits), label) { emptyMap() }
	}

	private fun queueTextureJob(job: TextureJob, label: String? = null, shows: (Long) -> Map<String, PendingTile>) {
		val token = textureTokens.incrementAndGet()
		val tiles = shows(token)
		synchronized(queueLock) {
			pendingTokens.add(token)
		}
		val caption = label ?: if (job is TextureJob.Edits && job.edits.any { it is WorkspaceTextureEdit.Pack }) {
			tr("texture.atlas.arranging")
		} else {
			tr("texture.atlas.updating")
		}
		syncActiveOperationLabel(caption)
		updateTextureWorkspace {
			it.copy(
				busy = true,
				progress = it.progress ?: 0f,
				operationLabel = caption,
				error = null,
				pending = if (tiles.isEmpty()) it.pending else it.pending + tiles,
			)
		}
		textureJobs.trySend(QueuedTextureJob(token, job, tiles.keys))
		synchronized(textureJobs) {
			if (textureWorker?.isActive != true) {
				textureWorker = vm.scope.launch { for (queued in textureJobs) runTextureJob(queued) }
			}
		}
	}

	private fun reportMonotonicProgress(fraction: Float) {
		val clamped = fraction.coerceIn(0f, 1f)
		updateTextureWorkspace { cur ->
			if (!cur.busy) cur
			else {
				val next = maxOf(cur.progress ?: 0f, clamped)
				if (next == cur.progress) cur else cur.copy(progress = next)
			}
		}
	}

	private fun finishTextureTokenUi(
		queued: QueuedTextureJob,
		acquiredCanvasBusy: Boolean,
		ownsActive: Boolean,
		isTakeOver: Boolean,
	) {
		val hasMore = synchronized(queueLock) { pendingTokens.isNotEmpty() }
		vm.mutateState { s ->
			val filteredPending = s.textureWorkspace.pending.filterNot { (id, tile) ->
				id in queued.tiles && tile.token == queued.token
			}
			val nextTexture = if (ownsActive || !hasMore) {
				val nextLabel = if (hasMore) s.textureWorkspace.operationLabel else null
				syncActiveOperationLabel(nextLabel)
				s.textureWorkspace.copy(
					busy = hasMore,
					progress = if (hasMore) 0f else null,
					operationLabel = nextLabel,
					externalAtlasTakenOver = if (isTakeOver) false else s.textureWorkspace.externalAtlasTakenOver,
					pending = filteredPending,
				)
			} else {
				s.textureWorkspace.copy(
					externalAtlasTakenOver = if (isTakeOver) false else s.textureWorkspace.externalAtlasTakenOver,
					pending = filteredPending,
				)
			}
			s.copy(
				canvasEditBusy = if (acquiredCanvasBusy) false else s.canvasEditBusy,
				textureWorkspace = nextTexture,
			)
		}
	}

	private suspend fun runTextureJob(queued: QueuedTextureJob) {
		val packing = queued.job is TextureJob.Edits && queued.job.edits.any { it is WorkspaceTextureEdit.Pack }
		val isTakeOver = queued.job is TextureJob.Edits && queued.job.edits.any { it is WorkspaceTextureEdit.TakeOver }
		val alreadyCancelled = synchronized(queueLock) {
			if (queued.token <= cancelledThroughToken) {
				pendingTokens.remove(queued.token)
				true
			} else {
				activeToken = queued.token
				false
			}
		}
		if (alreadyCancelled) {
			finishTextureTokenUi(queued, acquiredCanvasBusy = false, ownsActive = false, isTakeOver = isTakeOver)
			return
		}
		val acquiredCanvasBusy = AtomicBoolean(false)
		val job = vm.scope.launch {
			try {
				while (true) {
					ensureActive()
					val cur = vm._state.value
					if (!cur.workspaceEditBusy && !cur.editorDraftBusy && !cur.canvasEditBusy) break
					vm._state.first { !it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy }
				}
				ensureActive()
				vm.mutateState {
					it.copy(
						canvasEditBusy = true,
						statusText = if (packing) tr("texture.atlas.arranging") else it.statusText,
						textureWorkspace = it.textureWorkspace.copy(progress = 0f),
					)
				}
				acquiredCanvasBusy.set(true)
				val backend = requireNotNull(vm.workspaceBackend) { "Project workspace unavailable" }
				when (val payload = queued.job) {
					is TextureJob.Edits -> {
						val total = payload.edits.size.coerceAtLeast(1)
						payload.edits.forEachIndexed { idx, edit ->
							val stepStart = idx.toFloat() / total
							val stepSpan = 1f / total
							commitTextureEditNow(backend.captureTextures().state, edit) { stepFraction ->
								reportMonotonicProgress(stepStart + stepSpan * stepFraction)
							}
						}
					}
					is TextureJob.Batch -> {
						val view = backend.captureTextures()
						val port: WorkspaceDocumentPort = backend
						val progressContext = WorkspaceJobContext { fraction, _ ->
							reportMonotonicProgress(fraction)
						}
						AtlasEngine.addProgressListener { engineFraction ->
							reportMonotonicProgress(0.1f + 0.85f * engineFraction)
						}.use {
							withContext(
								Dispatchers.Default +
									WorkspaceExecution(view.projectId, view.state, MutationAuthor.USER) +
									progressContext,
							) {
								port.applyDocumentEdits(view.state, payload.summary, payload.operations, MutationAuthor.USER)
							}
						}
						updateTextureWorkspace { it.copy(revision = it.revision + 1) }
					}
				}
				reportMonotonicProgress(1f)
				val afterAtlas = backend.captureTextures().atlas()
				val maxPage = (afterAtlas.pages.size - 1).coerceAtLeast(0)
				vm.mutateState { s ->
					s.copy(
						statusText = if (packing) tr("texture.atlas.arranged", afterAtlas.pages.size, afterAtlas.tiles.size) else s.statusText,
						textureWorkspace = s.textureWorkspace.copy(selectedPage = s.textureWorkspace.selectedPage.coerceIn(0, maxPage)),
					)
				}
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				val message = if (failure is WorkspaceTileCollision) tr("texture.apply.collides", failure.layerIds.size)
				else failure.message ?: tr("texture.failed")
				vm.mutateState { state ->
					state.copy(
						statusText = if (packing) message else state.statusText,
						textureWorkspace = state.textureWorkspace.copy(
							error = message,
							externalAtlasTakenOver = if (isTakeOver) false else state.textureWorkspace.externalAtlasTakenOver,
						),
					)
				}
			}
		}
		synchronized(queueLock) {
			activeTextureJob = job
			if (queued.token <= cancelledThroughToken) {
				job.cancel(CancellationException("Texture operation cancelled by user"))
			}
		}
		try {
			job.join()
		} finally {
			val ownsActive: Boolean
			synchronized(queueLock) {
				if (activeTextureJob === job) activeTextureJob = null
				pendingTokens.remove(queued.token)
				ownsActive = activeToken == queued.token
				if (ownsActive) activeToken = 0L
			}
			finishTextureTokenUi(queued, acquiredCanvasBusy.get(), ownsActive, isTakeOver)
		}
	}

	suspend fun awaitTextureEdits() {
		vm._state.first { !it.textureWorkspace.busy }
	}

	suspend fun commitTextureEditNow(
		state: String,
		edit: WorkspaceTextureEdit,
		onProgress: ((Float) -> Unit)? = null,
	): WorkspaceTextureResult {
		val backend = requireNotNull(vm.workspaceBackend) { "Project workspace unavailable" }
		val port: WorkspaceTexturePort = backend
		val projectId = backend.captureTextures().projectId
		val progressLock = Any()
		var highestStage = 0f
		fun emit(fraction: Float) {
			val clamped = fraction.coerceIn(0f, 1f)
			val shouldEmit = synchronized(progressLock) {
				if (clamped > highestStage) {
					highestStage = clamped
					true
				} else false
			}
			if (shouldEmit) onProgress?.invoke(clamped)
		}
		val jobContext = WorkspaceJobContext { fraction, _ -> emit(fraction) }
		val result = AtlasEngine.addProgressListener { engineFraction ->
			// Map live AtlasEngine stage progress inside the solve/bake window without overshooting commit (0.95).
			val currentStage = synchronized(progressLock) { highestStage }
			val mapped = if (currentStage < 0.30f) {
				0.05f + 0.25f * engineFraction
			} else {
				0.30f + 0.65f * engineFraction
			}
			emit(mapped)
		}.use {
			withContext(Dispatchers.Default + WorkspaceExecution(projectId, state, MutationAuthor.USER) + jobContext) {
				port.editTexture(state, edit, MutationAuthor.USER)
			}
		}
		emit(1f)
		updateTextureWorkspace { it.copy(revision = it.revision + 1) }
		return result
	}

	fun saveAtlasPage(snapshot: TextureSnapshot, page: Int, file: File) {
		vm.scope.launch {
			try {
				withContext(Dispatchers.IO) { file.writeBytes(snapshot.pagePng(page)) }
				vm.mutateState { it.copy(statusText = tr("texture.menu.savePage.done", file.name)) }
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				updateTextureWorkspace { it.copy(error = tr("texture.menu.savePage.failed", failure.message ?: file.name)) }
			}
		}
	}
}
