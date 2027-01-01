/** Camera, hit-testing, keyboard, and tile manipulation gesture controller for the atlas canvas. */
package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.ui.BoundingHandle
import io.github.psd2live.ui.TransformHandles
import io.github.psd2live.ui.state.KeyCapture
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.TextureDensity
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.turnDegrees
import io.github.psd2live.ui.views.CanvasNavigation
import kotlin.math.max
import kotlin.math.min

/**
 * Interactive camera, hit-testing, cursor, keyboard, and multi-select tile drag/scale/rotate/marquee
 * gesture controller extracted from [AtlasPageView]. Supports dragging all selected tiles together and
 * dropping dragged tiles directly onto page thumbnails in [AtlasPageStrip].
 */
internal class AtlasGestureController(
	private val vm: PSD2LiveViewModel,
	private val live: AtlasLiveState,
	private val focusRequester: FocusRequester,
	private val onMenu: (AtlasMenu?) -> Unit,
) {
	var gpu: WindowGpu? = null
	var snapshot: TextureSnapshot? = null
	var tiles: List<WorkspaceAtlasTile> = emptyList()
	var selected: Set<String> = emptySet()
	var selection: List<String> = emptyList()
	var busy: Boolean = false
	var externalReadOnly: Boolean = false
	var keymap: Keymap? = null
	var keyCapture: KeyCapture? = null
	var pageWidth: Int = 1
	var pageHeight: Int = 1
	var handles: TransformHandles = TransformHandles(edges = false, unit = 1f)
	var canvasOrigin: Offset = Offset.Zero

	fun currentTransform(): PageTransform = live.transform(pageWidth, pageHeight)

	fun hit(point: Offset): WorkspaceAtlasTile? {
		val at = currentTransform().toPage(point)
		return tiles.filter { TileFrame.of(it).contains(at.x, at.y) }.minByOrNull { it.width.toLong() * it.height }
	}

	fun hitGrip(point: Offset): Pair<WorkspaceAtlasTile, BoundingHandle>? {
		if (externalReadOnly) return null
		val transform = currentTransform()
		val anchors = live.anchors
		val h = handles
		for (tile in tiles) {
			if (tile.layerId !in selected) continue
			val handle = io.github.psd2live.ui.transformRingAt(point, boxOf(TileFrame.of(tile), transform, anchors[tile.layerId]), h)
			if (handle != BoundingHandle.NONE) return tile to handle
		}
		return null
	}

	fun refreshCursor(knownOverTile: Boolean? = null) {
		val ptr = live.pointer
		val densityDrag = live.densityDrag
		val cursor = atlasCursor(
			panning = live.panFrom != null || live.zoomDrag != null,
			space = live.space,
			moving = live.tileDrag != null,
			boxing = live.marquee != null,
			grip = (densityDrag?.let { d -> d.handle to (tiles.firstOrNull { it.layerId == d.primary }?.rotation ?: 0f) })
				?: live.turnDrag?.let { BoundingHandle.ROTATE to 0f }
				?: live.anchorDrag?.let { BoundingHandle.ANCHOR to 0f }
				?: ptr?.takeIf { !busy && !externalReadOnly }?.let { at -> hitGrip(at)?.let { (tile, handle) -> handle to tile.rotation } },
			overTile = knownOverTile ?: (ptr?.let { hit(it) } != null),
		)
		live.setCursor(cursor)
	}

	fun bounds(tile: WorkspaceAtlasTile): Rect =
		Rect(tile.x.toFloat(), tile.y.toFloat(), (tile.x + tile.width).toFloat(), (tile.y + tile.height).toFloat())

	fun frame(rect: Rect) {
		val vs = live.viewSize
		if (vs.width <= 0 || rect.width <= 0f || rect.height <= 0f) return
		val pw = pageWidth; val ph = pageHeight
		val fit = min((vs.width - ATLAS_PAGE_MARGIN * 2) / pw, (vs.height - ATLAS_PAGE_MARGIN * 2) / ph).coerceAtLeast(1e-4f)
		val target = min((vs.width - ATLAS_PAGE_MARGIN * 4) / rect.width, (vs.height - ATLAS_PAGE_MARGIN * 4) / rect.height)
		val nextZoom = (target / fit).coerceIn(CanvasNavigation.MIN_ZOOM.toFloat(), CanvasNavigation.MAX_ZOOM.toFloat())
		val nextScale = fit * nextZoom
		live.zoom = nextZoom
		live.pan = Offset(
			vs.width / 2f - rect.center.x * nextScale - (vs.width - pw * nextScale) / 2f,
			vs.height / 2f - rect.center.y * nextScale - (vs.height - ph * nextScale) / 2f,
		)
		live.notifyChange(gpu)
		refreshCursor()
	}

	fun resetView() {
		live.zoom = 1f; live.pan = Offset.Zero; live.notifyChange(gpu); refreshCursor()
	}

	fun frameSelection() {
		val chosen = tiles.filter { it.layerId in selected }.map(::bounds)
		if (chosen.isEmpty()) { resetView(); return }
		frame(Rect(chosen.minOf { it.left }, chosen.minOf { it.top }, chosen.maxOf { it.right }, chosen.maxOf { it.bottom }))
	}

	fun zoomAbout(at: Offset, wheelDelta: Float) {
		val pw = pageWidth; val ph = pageHeight
		val before = live.transform(pw, ph).toPage(at)
		val next = CanvasNavigation.wheelZoom(live.zoom.toDouble(), wheelDelta).toFloat()
		live.zoom = next
		val nextScale = live.fitScale(pw, ph) * next
		val vs = live.viewSize
		live.pan = Offset(at.x - (vs.width - pw * nextScale) / 2f - before.x * nextScale, at.y - (vs.height - ph * nextScale) / 2f - before.y * nextScale)
		live.notifyChange(gpu)
		refreshCursor()
	}

	fun runAtlasCommand(action: ShortcutAction?): Boolean = when (action) {
		ShortcutAction.CANCEL -> {
			if (live.hasActiveGesture()) { live.clearActiveGestures(gpu); refreshCursor() }
			else vm.selectLayer(null)
			true
		}
		ShortcutAction.FRAME_VIEW -> { frameSelection(); true }
		ShortcutAction.RESET_CAMERA -> { resetView(); true }
		ShortcutAction.SELECT_ALL -> { vm.selectLayers(tiles.map { it.layerId }); true }
		else -> false
	}

	@OptIn(ExperimentalComposeUiApi::class)
	fun modifier(page: Int, pw: Int, ph: Int, density: Float): Modifier = Modifier
		.focusRequester(focusRequester)
		.onKeyEvent { event ->
			if (keyCapture != null) return@onKeyEvent false
			if (event.key == Key.Spacebar) {
				val down = event.type == KeyEventType.KeyDown
				if (live.space != down) { live.space = down; refreshCursor() }
				return@onKeyEvent true
			}
			if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
			runAtlasCommand(keymap?.match(event, ShortcutScope.CANVAS))
		}
		.focusable()
		.onPointerEvent(PointerEventType.Scroll) { event ->
			val change = event.changes.firstOrNull() ?: return@onPointerEvent
			val notch = wheelBindingOf(change.scrollDelta, event.keyboardModifiers)
			if (keyCapture == null && runAtlasCommand(keymap?.mouseCommand(notch, ShortcutScope.CANVAS))) {
				change.consume(); return@onPointerEvent
			}
			val delta = if (change.scrollDelta.y != 0f) change.scrollDelta.y else change.scrollDelta.x
			if (delta != 0f) { zoomAbout(change.position, delta); change.consume() }
		}
		.onPointerEvent(PointerEventType.Press) { event ->
			val change = event.changes.firstOrNull() ?: return@onPointerEvent
			focusRequester.requestFocus()
			val pressed = buttonBindingOf(event.button, event.keyboardModifiers)
			val gesture = if (keyCapture == null) keymap?.gesture(pressed) else null
			when {
				CanvasNavigation.pans(gesture, event.button, live.space) -> {
					live.panFrom = change.position; live.panButton = event.button; refreshCursor(); change.consume()
				}
				gesture == ShortcutAction.ZOOM_DRAG -> {
					live.zoomDrag = change.position to change.position.y; live.panButton = event.button; refreshCursor(); change.consume()
				}
				keyCapture == null && runAtlasCommand(keymap?.mouseCommand(pressed, ShortcutScope.CANVAS)) -> change.consume()
				event.button == PointerButton.Secondary -> {
					val tile = hit(change.position)
					if (tile != null && tile.layerId !in selected) vm.selectLayer(tile.layerId)
					onMenu(AtlasMenu(change.position, tile?.layerId))
					change.consume()
				}
			}
		}
		.onPointerEvent(PointerEventType.Move) { event ->
			val change = event.changes.firstOrNull() ?: return@onPointerEvent
			live.pointer = change.position
			live.zoomDrag?.let { (anchor, lastY) ->
				zoomAbout(anchor, (change.position.y - lastY) / (24f * density))
				live.zoomDrag = anchor to change.position.y; change.consume(); return@onPointerEvent
			}
			live.panFrom?.let { from ->
				live.pan += change.position - from; live.panFrom = change.position; live.notifyChange(gpu); change.consume(); return@onPointerEvent
			}
			val hitTile = hit(change.position)
			val nextHover = hitTile?.layerId
			val hoverChanged = nextHover != live.hovered
			live.hovered = nextHover
			if (hoverChanged) live.notifyChange(gpu)
			refreshCursor(knownOverTile = hitTile != null)
		}
		.onPointerEvent(PointerEventType.Release) { event ->
			if ((live.panFrom != null || live.zoomDrag != null) && (event.button == live.panButton || !event.buttons.areAnyPressed)) {
				live.panFrom = null; live.zoomDrag = null; live.panButton = null; refreshCursor()
			}
		}
		.onPointerEvent(PointerEventType.Exit) {
			val changed = live.hovered != null
			live.hovered = null; live.pointer = null
			if (changed) live.notifyChange(gpu)
			refreshCursor()
		}
		.pointerInput(page, pw, ph) {
			awaitEachGesture {
				val down = awaitFirstDown(requireUnconsumed = false)
				val event = currentEvent
				focusRequester.requestFocus()
				val gesture = keymap?.gesture(buttonBindingOf(event.button, event.keyboardModifiers))
				if (live.panFrom != null || live.zoomDrag != null || gesture != null ||
					CanvasNavigation.pans(gesture, event.button, live.space) || event.button == PointerButton.Secondary
				) return@awaitEachGesture
				if (event.button != null && event.button != PointerButton.Primary) return@awaitEachGesture
				val select = CanvasNavigation.selectMode(event.keyboardModifiers)
				val snapshotAtStart = snapshot ?: return@awaitEachGesture

				val handle = if (select == CanvasNavigation.SelectMode.REPLACE && !busy && !externalReadOnly) hitGrip(down.position) else null
				if (handle != null && handle.second == BoundingHandle.ANCHOR) {
					val tile = handle.first
					val box = boxOf(TileFrame.of(tile), currentTransform(), live.anchors[tile.layerId])
					live.anchorDrag = tile.layerId; live.notifyChange(gpu); refreshCursor()
					while (true) {
						val move = awaitPointerEvent()
						val change = move.changes.firstOrNull { it.id == down.id } ?: break
						if (!change.pressed || !move.buttons.isPrimaryPressed) break
						val uv = box.anchorDraggedTo(change.position, handles.unit)
						val nextAnchors = if (uv == null) live.anchors - tile.layerId else live.anchors + (tile.layerId to uv)
						if (nextAnchors != live.anchors) { live.anchors = nextAnchors; live.notifyChange(gpu) }
						change.consume()
					}
					live.anchorDrag = null; live.notifyChange(gpu); refreshCursor()
					return@awaitEachGesture
				}
				if (handle != null && handle.second == BoundingHandle.ROTATE) {
					val tile = handle.first
					val frame = TileFrame.of(tile)
					val uv = live.anchors[tile.layerId] ?: Offset(0.5f, 0.5f)
					val anchor = frame.toPage(uv.x * frame.contentWidth, uv.y * frame.contentHeight).let { Offset(it[0], it[1]) }
					val pressed = currentTransform().toPage(down.position)
					var drag = TurnDrag(tile.layerId, tile.rotation, tile.x, tile.y, tile.width, tile.height)
					live.turnDrag = drag; live.notifyChange(gpu); refreshCursor()
					while (true) {
						val move = awaitPointerEvent()
						val change = move.changes.firstOrNull { it.id == down.id } ?: break
						if (!change.pressed || !move.buttons.isPrimaryPressed) break
						var rotation = io.github.psd2live.document.normalizedRotation(tile.rotation + turnDegrees(anchor, pressed, currentTransform().toPage(change.position), false))
						if (move.keyboardModifiers.isShiftPressed) rotation = io.github.psd2live.document.normalizedRotation(Math.round(rotation / 15f) * 15f)
						val turned = turnedTile(tile, anchor, rotation)
						drag = drag.copy(
							rotation = rotation,
							x = turned.x,
							y = turned.y,
							width = turned.width,
							height = turned.height,
							collides = vm.texturePlacementCollides(snapshotAtStart, mapOf(tile.layerId to turned)),
						)
						live.turnDrag = drag; live.notifyChange(gpu); change.consume()
					}
					live.turnDrag = null; live.notifyChange(gpu); refreshCursor()
					if (drag.rotation != tile.rotation || drag.x != tile.x || drag.y != tile.y) {
						vm.placeTextureTiles(
							snapshotAtStart,
							mapOf(
								tile.layerId to tile.copy(
									x = drag.x,
									y = drag.y,
									width = drag.width,
									height = drag.height,
									rotation = drag.rotation,
									rotatedOffsetX = 0f,
									rotatedOffsetY = 0f,
								),
							),
							"texture.rotate.collides",
						)
					}
					return@awaitEachGesture
				}
				if (handle != null) {
					val (tile, corner) = handle
					val frameAtStart = TileFrame.of(tile)
					val (grip, opposite) = cornerPoints(corner, frameAtStart.contentWidth, frameAtStart.contentHeight)
					val uv = live.anchors[tile.layerId] ?: Offset(0.5f, 0.5f)
					val anchorPoint = Offset(uv.x * frameAtStart.contentWidth, uv.y * frameAtStart.contentHeight)
					fun pagePt(point: Offset) = frameAtStart.toPage(point.x, point.y).let { Offset(it[0], it[1]) }
					val primaryDensity = vm.shownTextureDensity(snapshotAtStart, tile.layerId)
					var drag = DensityDrag(selection, tile.layerId, opposite, corner, 1f)
					live.densityDrag = drag; live.notifyChange(gpu); refreshCursor()
					while (true) {
						val move = awaitPointerEvent()
						val change = move.changes.firstOrNull { it.id == down.id } ?: break
						if (!change.pressed || !move.buttons.isPrimaryPressed) break
						val fixed = if (move.keyboardModifiers.isAltPressed && (pagePt(anchorPoint) - pagePt(grip)).getDistance() > 1e-3f) anchorPoint else opposite
						val start = (pagePt(grip) - pagePt(fixed)).getDistance()
						val distance = (currentTransform().toPage(change.position) - pagePt(fixed)).getDistance()
						val densityVal = TextureDensity.dragged(primaryDensity, start, distance)
						drag = drag.copy(anchor = fixed, factor = densityVal / primaryDensity)
						val placed = tiles.filter { it.layerId in drag.layerIds }.associate { it.layerId to scaledTile(it, drag) }
						drag = drag.copy(collides = vm.texturePlacementCollides(snapshotAtStart, placed))
						live.densityDrag = drag; live.notifyChange(gpu); change.consume()
					}
					live.densityDrag = null; live.notifyChange(gpu); refreshCursor()
					if (drag.factor != 1f) {
						val placed = tiles.filter { it.layerId in drag.layerIds }.associate { t ->
							t.layerId to scaledTile(t, drag).copy(density = TextureDensity.clamp(vm.shownTextureDensity(snapshotAtStart, t.layerId) * drag.factor))
						}
						vm.placeTextureTiles(snapshotAtStart, placed)
					}
					return@awaitEachGesture
				}

				val tile = hit(down.position)
				if (tile == null) {
					var box: Rect? = null
					while (true) {
						val move = awaitPointerEvent()
						val change = move.changes.firstOrNull { it.id == down.id } ?: break
						if (!change.pressed || !move.buttons.isPrimaryPressed) break
						if (box == null && (change.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
						val firstBox = box == null
						box = Rect(
							Offset(min(down.position.x, change.position.x), min(down.position.y, change.position.y)),
							Offset(max(down.position.x, change.position.x), max(down.position.y, change.position.y)),
						)
						live.marquee = box; live.notifyChange(gpu)
						if (firstBox) refreshCursor()
						change.consume()
					}
					if (live.marquee != null) { live.marquee = null; live.notifyChange(gpu); refreshCursor() }
					if (box == null) {
						if (select == CanvasNavigation.SelectMode.REPLACE) vm.selectLayer(null)
					} else {
						val transform = currentTransform()
						val from = transform.toPage(box.topLeft); val to = transform.toPage(box.bottomRight)
						val ids = tiles.filter { t -> bounds(t).let { it.left < to.x && it.right > from.x && it.top < to.y && it.bottom > from.y } }.map { it.layerId }
						when (select) {
							CanvasNavigation.SelectMode.REPLACE -> vm.selectLayers(ids)
							CanvasNavigation.SelectMode.ADD -> vm.selectLayers(ids, additive = true)
							CanvasNavigation.SelectMode.SUBTRACT -> vm.deselectLayers(ids)
						}
					}
					return@awaitEachGesture
				}

				val wasSelected = tile.layerId in selected
				when {
					select == CanvasNavigation.SelectMode.SUBTRACT -> vm.selectLayer(tile.layerId, subtractive = true)
					select == CanvasNavigation.SelectMode.ADD -> vm.selectLayer(tile.layerId, additive = true)
					!wasSelected -> vm.selectLayer(tile.layerId)
				}
				val draggedIds = when {
					select == CanvasNavigation.SelectMode.ADD -> (selected + tile.layerId).toList()
					wasSelected && selected.size > 1 -> selected.toList()
					else -> listOf(tile.layerId)
				}
				val start = currentTransform().toPage(down.position)
				var dragging = false
				while (true) {
					val move = awaitPointerEvent()
					val change = move.changes.firstOrNull { it.id == down.id } ?: break
					if (!change.pressed || !move.buttons.isPrimaryPressed) break
					val distance = (change.position - down.position).getDistance()
					if (!dragging && (distance < viewConfiguration.touchSlop || busy || externalReadOnly || select == CanvasNavigation.SelectMode.SUBTRACT)) continue
					val startedDrag = !dragging
					dragging = true
					val at = currentTransform().toPage(change.position)
					val dx = at.x - start.x
					val dy = at.y - start.y
					val dropPage = live.pageTargetAt(canvasOrigin + change.position)?.takeIf { it != page }
					live.dragDropPage.value = dropPage
					val draft = vm.draggedTextureTiles(snapshotAtStart, tile.layerId, draggedIds, dx, dy)
					live.tileDrag = draft?.copy(targetPage = dropPage)
					live.notifyChange(gpu)
					if (startedDrag) refreshCursor()
					change.consume()
				}
				val dropped = live.tileDrag
				if (dropped != null || live.dragDropPage.value != null) {
					live.tileDrag = null
					live.dragDropPage.value = null
					live.notifyChange(gpu)
					refreshCursor()
				}
				if (dragging && dropped != null) {
					vm.moveTextureTile(snapshotAtStart, dropped)
					live.lastClick = null
				} else {
					if (wasSelected && select == CanvasNavigation.SelectMode.REPLACE && selected.size > 1) vm.selectLayer(tile.layerId)
					val now = System.currentTimeMillis()
					val previous = live.lastClick
					if (previous != null && previous.first == tile.layerId && now - previous.second < 350L) {
						frame(bounds(tile)); live.lastClick = null
					} else live.lastClick = tile.layerId to now
				}
			}
		}
}
