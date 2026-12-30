package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.WorkspaceAtlasTile
import io.github.psd2live.core.TileTurn
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.CanvasGpu
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.ui.BoundingBox
import io.github.psd2live.ui.BoundingHandle
import io.github.psd2live.ui.CanvasCursors
import io.github.psd2live.ui.TransformFrame
import io.github.psd2live.ui.TransformHandles
import io.github.psd2live.ui.components.CompactMenuDivider
import io.github.psd2live.ui.components.CompactMenuItem
import io.github.psd2live.ui.components.CompactMenuSection
import io.github.psd2live.ui.components.IconLock
import io.github.psd2live.ui.components.IconMeshWireframe
import io.github.psd2live.ui.components.IconTextureView
import io.github.psd2live.ui.components.TreeContextMenu
import io.github.psd2live.ui.drawTransformBox
import io.github.psd2live.ui.rotateAbout
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.TextureDensity
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.TileDragDraft
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.shownAs
import io.github.psd2live.ui.state.shownTiles
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.theme.frostedGlass
import io.github.psd2live.ui.turnDegrees
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.utils.rgbaImageBitmap
import io.github.psd2live.ui.views.CanvasNavigation
import io.github.psd2live.ui.views.CanvasOptionsRail
import io.github.psd2live.ui.views.CompositedCanvas
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.LiveSkiaFonts
import io.github.psd2live.ui.views.LocalAwtWindow
import io.github.psd2live.ui.views.RailDivider
import io.github.psd2live.ui.views.RailToggle
import io.github.psd2live.ui.views.SessionAction
import io.github.psd2live.ui.views.SessionTopBar
import io.github.psd2live.ui.views.drawGpuFrame
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.FilterBlurMode
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.MaskFilter
import org.jetbrains.skia.RRect
import org.jetbrains.skia.TextLine
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Page sizes the budget offers; the command accepts any power of two from 256. */
internal val ATLAS_PAGE_SIZES = listOf(1024, 2048, 4096, 8192, 16384)

/** The committed texture snapshot the texture views read, captured again after every commit, undo or rebuild. */
@Composable
internal fun rememberTextureSnapshot(state: PSD2LiveState, vm: PSD2LiveViewModel): TextureSnapshot? =
	remember(state.previewModel, state.historySnapshot?.headNodeId, state.textureWorkspace.revision, state.projectOpenGeneration) {
		vm.textureSnapshot()
	}

/** The selection as texture layer ids of [snapshot], primary first. */
internal fun textureSelection(state: PSD2LiveState, snapshot: TextureSnapshot): List<String> =
	(listOfNotNull(state.selectedLayerId) + state.selectedLayerIds)
		.mapNotNull { snapshot.textureLayerId(it, state.previewModel) }.distinct()
		.filter { snapshot.layer(it)?.deleted != true }

/**
 * The texture workspace's atlas page, edited the way the edit canvas edits the model. The page fills the view;
 * the page switcher, packing and budget menus, view toggles and a status pill float over it.
 *
 * - Click selects a tile's layer and dragging over empty page draws a selection box; Shift adds, Alt takes away.
 * - Dragging a tile pins it where it is dropped; dragging a selected tile's corner scales its texture density
 *   (and the rest of the selection's by the same ratio) along the slider's quarter-power-of-two grid.
 * - Each drag commits once, on release. Right-click opens the tile's or the page's menu.
 * - The wheel zooms around the pointer, the middle button or Space + drag pans, and the canvas camera shortcuts
 *   (frame, reset) and Ctrl+A work here too. Double-click frames a tile.
 */
@Composable
fun AtlasPageView(state: PSD2LiveState, vm: PSD2LiveViewModel, modifier: Modifier = Modifier) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val snapshot = rememberTextureSnapshot(state, vm)
	Box(modifier.fillMaxSize().background(colors.windowBackground)) {
		if (snapshot == null || snapshot.atlas.pages.isEmpty()) {
			Text(tr("texture.atlas.empty"), style = typography.body.copy(fontSize = 11.5.sp), color = colors.textMuted,
				modifier = Modifier.align(Alignment.Center).padding(12.dp))
			return@Box
		}
		val page = state.textureWorkspace.selectedPage.coerceIn(0, snapshot.atlas.pages.lastIndex)
		AtlasPageCanvas(state, vm, snapshot, page)
	}
}

/**
 * Where the atlas page last showed, for the development tools that drive the real window: the view's top left in
 * window pixels and its camera (left, top, scale). Written on the UI thread, read by the tools.
 */
internal object AtlasPageProbe {
	@Volatile var origin: Offset = Offset.Zero
	@Volatile var camera: FloatArray = floatArrayOf(0f, 0f, 1f)
	/** Draws that showed a tile a gesture lifts, and of those the ones whose GPU frame already had it lifted. */
	val liftedDraws = java.util.concurrent.atomic.AtomicInteger()
	val liftedGpuFrames = java.util.concurrent.atomic.AtomicInteger()
}

/**
 * Live density-slider preview factors (layer id -> ratio) keyed by [PSD2LiveViewModel] identity so dragging
 * the inspector slider updates [AtlasPageView] directly through `liveVersion` without mutating global `_uiState`.
 */
internal object AtlasLiveDensityPreview {
	private class Entry {
		@Volatile var factors: Map<String, Float> = emptyMap()
		@Volatile var version: Long = 0L
		val fallbackTick = mutableStateOf(0L)
	}

	private val byVm = java.util.WeakHashMap<PSD2LiveViewModel, Entry>()

	private fun entry(vm: PSD2LiveViewModel): Entry = synchronized(byVm) {
		byVm.getOrPut(vm) { Entry() }
	}

	fun set(vm: PSD2LiveViewModel, factors: Map<String, Float>) {
		val e = entry(vm)
		if (e.factors == factors) return
		e.factors = factors
		val next = e.version + 1L
		e.version = next
		if (SkiaGpu.hasActiveCompositor()) {
			SkiaGpu.requestAllRedraws()
		} else {
			e.fallbackTick.value = next
		}
	}

	fun clear(vm: PSD2LiveViewModel) = set(vm, emptyMap())

	fun factors(vm: PSD2LiveViewModel): Map<String, Float> = entry(vm).factors

	fun version(vm: PSD2LiveViewModel): Long = entry(vm).version

	fun readFallbackTick(vm: PSD2LiveViewModel): Long = entry(vm).fallbackTick.value
}

private const val ATLAS_PAGE_MARGIN = 24f
private val DASH_GHOST = PathEffect.dashPathEffect(floatArrayOf(4f, 3f))
private val DASH_SHAPED = PathEffect.dashPathEffect(floatArrayOf(2f, 3f))
private val DASH_MARQUEE = PathEffect.dashPathEffect(floatArrayOf(5f, 3f))

/**
 * High-frequency interactive camera, hover and drag state for [AtlasPageCanvas], kept off Compose snapshot state
 * behind [version] so panning, zooming, hovering and dragging never trigger Compose recomposition or full-window
 * Skia Picture replay when the window composites.
 */
internal class AtlasLiveState {
	@Volatile var zoom: Float = 1f
	@Volatile var pan: Offset = Offset.Zero
	@Volatile var hovered: String? = null
	@Volatile var viewSize: IntSize = IntSize.Zero
	@Volatile var marquee: Rect? = null
	@Volatile var densityDrag: DensityDrag? = null
	@Volatile var turnDrag: TurnDrag? = null
	/** The tile whose anchor is being dragged. */
	@Volatile var anchorDrag: String? = null
	/** Each tile's anchor, as a point of its box (see [TransformFrame.anchorUv]); a tile not here turns about its centre. */
	@Volatile var anchors: Map<String, Offset> = emptyMap()
	@Volatile var tileDrag: TileDragDraft? = null
	@Volatile var space: Boolean = false
	/** Where the pointer was at the last step of a pan, while one is in progress. */
	@Volatile var panFrom: Offset? = null
	/** The button that started the pan, whose release ends it. */
	@Volatile var panButton: PointerButton? = null
	/** While a zoom drag is in progress: the point it zooms about and the pointer's last height. */
	@Volatile var zoomDrag: Pair<Offset, Float>? = null
	/** The pointer over the view, for handles and cursor; null once it leaves. */
	@Volatile var pointer: Offset? = null
	/** Monotonic counter polled by [CompositedCanvas] `liveVersion` to redraw composited atlas frames. */
	@Volatile var version: Long = 0L
		private set

	var lastClick: Pair<String, Long>? = null
	var boundPage: Int = -1
	var boundSnapshot: TextureSnapshot? = null
	val overlayCache = AtlasOverlaySceneCache()
	val scratchOutline = Path()

	/** Fallback invalidation tick written only when not compositing; read only inside draw lambdas. */
	val fallbackTick = mutableStateOf(0L)
	/** Isolated cursor state read only by [AtlasCursorHost] so cursor transitions never recompose the atlas view. */
	val cursorState = mutableStateOf(java.awt.Cursor.getDefaultCursor())

	fun fitScale(pageWidth: Int, pageHeight: Int): Float {
		val vs = viewSize
		return if (vs.width <= 0) 1f else
			min((vs.width - ATLAS_PAGE_MARGIN * 2) / pageWidth, (vs.height - ATLAS_PAGE_MARGIN * 2) / pageHeight).coerceAtLeast(1e-4f)
	}

	fun transform(pageWidth: Int, pageHeight: Int): PageTransform {
		val vs = viewSize
		val scale = fitScale(pageWidth, pageHeight) * zoom
		return PageTransform(
			(vs.width - pageWidth * scale) / 2f + pan.x,
			(vs.height - pageHeight * scale) / 2f + pan.y,
			scale,
		)
	}

	fun notifyChange(gpu: WindowGpu?) {
		val next = version + 1L
		version = next
		if (gpu != null && gpu.composited.value) {
			gpu.requestRedraw()
		} else {
			fallbackTick.value = next
		}
	}

	/** Synchronizes page/snapshot resets during composition without writing snapshot state. */
	fun syncPageAndSnapshot(page: Int, snapshot: TextureSnapshot, gpu: WindowGpu?) {
		if (boundPage != page) {
			boundPage = page
			boundSnapshot = snapshot
			zoom = 1f
			pan = Offset.Zero
			hovered = null
			version++
			gpu?.requestRedraw()
		} else if (boundSnapshot !== snapshot) {
			boundSnapshot = snapshot
			if (hovered != null) {
				hovered = null
				version++
				gpu?.requestRedraw()
			}
		}
	}

	fun setViewSize(size: IntSize, gpu: WindowGpu?) {
		if (size == viewSize) return
		viewSize = size
		notifyChange(gpu)
	}

	fun setCursor(cursor: java.awt.Cursor) {
		if (cursorState.value !== cursor) cursorState.value = cursor
	}

	fun hasActiveGesture(): Boolean =
		tileDrag != null || densityDrag != null || turnDrag != null || anchorDrag != null || marquee != null

	fun clearActiveGestures(gpu: WindowGpu?) {
		if (!hasActiveGesture()) return
		tileDrag = null
		densityDrag = null
		turnDrag = null
		anchorDrag = null
		marquee = null
		notifyChange(gpu)
	}
}

/** Page-to-view mapping: a texture pixel (x, y) shows at (left + x * scale, top + y * scale). */
internal data class PageTransform(val left: Float, val top: Float, val scale: Float) {
	fun toView(x: Float, y: Float) = Offset(left + x * scale, top + y * scale)
	fun toPage(point: Offset) = Offset((point.x - left) / scale, (point.y - top) / scale)
	fun rect(x: Float, y: Float, width: Float, height: Float) = Rect(toView(x, y), Size(width * scale, height * scale))
}

/**
 * A corner-handle drag in flight: [factor] scales every selected tile's density about tile point [anchor] of [primary] -
 * the grabbed [handle]'s opposite corner, or with Alt the tile's anchor; [collides] when a tile would then meet another
 * by their meshes (or leave the page), so the release changes nothing.
 */
internal data class DensityDrag(val layerIds: List<String>, val primary: String, val anchor: Offset, val handle: BoundingHandle, val factor: Float,
                                val collides: Boolean = false)

/** A turn in flight: [layerId]'s tile at [rotation] degrees with its top left at [x], [y]; [collides] as for a [DensityDrag]. */
internal data class TurnDrag(val layerId: String, val rotation: Float, val x: Int, val y: Int, val collides: Boolean = false)

/**
 * Where a corner drag puts [tile] (as the atlas shows it), in whole texture pixels: the grabbed tile keeps its tile point
 * [DensityDrag.anchor] where it is, through its turn; the others keep their top left. The preview, the overlap test and
 * the session all take this one placement.
 */
private fun scaledTile(tile: WorkspaceAtlasTile, drag: DensityDrag): WorkspaceAtlasTile {
	val width = Math.round(tile.width * drag.factor).coerceAtLeast(1); val height = Math.round(tile.height * drag.factor).coerceAtLeast(1)
	if (tile.layerId != drag.primary) return tile.copy(width = width, height = height)
	val frame = TileFrame.of(tile)
	val fixed = frame.toPage(drag.anchor.x, drag.anchor.y)
	// The same point of the new size, sitting where the old one was.
	val corner = Offset(drag.anchor.x * width / tile.width, drag.anchor.y * height / tile.height)
	val r = Math.toRadians(tile.rotation.toDouble()); val c = kotlin.math.cos(r).toFloat(); val s = kotlin.math.sin(r).toFloat()
	val dx = corner.x - width / 2f; val dy = corner.y - height / 2f
	val cx = fixed[0] - (c * dx - s * dy); val cy = fixed[1] - (s * dx + c * dy)
	return tile.copy(x = Math.round(cx - width / 2f), y = Math.round(cy - height / 2f), width = width, height = height)
}

/** What a right-click opened its menu on: a tile's layer, or the page itself. */
private data class AtlasMenu(val at: Offset, val layerId: String?)

/**
 * [frame] as the edit canvas's transform box, in the view: upright inside a frame turned with the tile about its centre,
 * its anchor at [anchor] of the tile (null: the centre).
 */
private fun boxOf(frame: TileFrame, transform: PageTransform, anchor: Offset?): TransformFrame {
	val c = transform.toView(frame.centre.x, frame.centre.y)
	val hw = frame.width * transform.scale / 2f; val hh = frame.height * transform.scale / 2f
	return TransformFrame(BoundingBox(c.x - hw, c.y - hh, c.x + hw, c.y + hh), c, frame.rotation).withAnchor(anchor)
}

/** The tile point a corner [handle] sits on, in a [width] x [height] tile, and the one opposite it. */
private fun cornerPoints(handle: BoundingHandle, width: Float, height: Float): Pair<Offset, Offset> = when (handle) {
	BoundingHandle.TOP_LEFT -> Offset(0f, 0f) to Offset(width, height)
	BoundingHandle.TOP_RIGHT -> Offset(width, 0f) to Offset(0f, height)
	BoundingHandle.BOTTOM_LEFT -> Offset(0f, height) to Offset(width, 0f)
	else -> Offset(width, height) to Offset(0f, 0f)
}

/** [tile] turned to [rotation] degrees about the page point [anchor], in whole texture pixels. */
private fun turnedTile(tile: WorkspaceAtlasTile, anchor: Offset, rotation: Float): WorkspaceAtlasTile {
	val centre = TileFrame.of(tile).centre.rotateAbout(anchor, rotation - tile.rotation)
	return tile.copy(x = Math.round(centre.x - tile.width / 2f), y = Math.round(centre.y - tile.height / 2f), rotation = rotation)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun AtlasPageCanvas(state: PSD2LiveState, vm: PSD2LiveViewModel, snapshot: TextureSnapshot, page: Int) {
	val colors = LocalToolColors.current
	val texture = state.textureWorkspace
	val atlas = snapshot.atlas
	val pageInfo = atlas.pages[page]
	// The tiles as the atlas shows them: committed, under the queued commits and the edit session.
	val overlay = texture.shown
	val tiles = remember(snapshot, page, overlay) { snapshot.shownTiles(page, overlay) }
	// Tiles are drawn from their layers' rasters, so a moved or rescaled tile shows at once, without waiting for
	// the page to be composed and converted.
	// The GPU renderer draws the page's texels and wireframes when it can, as it does the edit canvas's artwork; the
	// Compose drawing below stays the fallback.
	val softwareCanvas by AppSettings.softwareCanvasFlow.collectAsState()
	val awtWindow = LocalAwtWindow.current
	val gpu = rememberWindowGpu()
	val gpuReady = !softwareCanvas && gpu != null && !CanvasGpu.failed
	val atlasComposited = gpuReady
	val renderKey = remember { "atlas-page-" + java.util.UUID.randomUUID() }
	DisposableEffect(renderKey) { onDispose { CanvasGpu.release(renderKey) } }
	val tileImages = rememberTileImages(snapshot, enabled = !gpuReady)
	val rawPageRaster = rememberRawPageRaster(snapshot, page, enabled = tiles.isEmpty() && texture.showPage)
	val rawPageBitmap = remember(rawPageRaster, gpuReady) {
		if (gpuReady || rawPageRaster == null) null else rgbaImageBitmap(rawPageRaster.width, rawPageRaster.height, rawPageRaster.rgba)
	}
	val masks = remember(snapshot, tiles) { tiles.filter { it.shaped }.associate { it.layerId to maskPath(snapshot.shape(it, it.x, it.y)) } }
	val maskCells = remember(snapshot, tiles) { tiles.filter { it.shaped }.associate { it.layerId to maskRects(snapshot.shape(it, it.x, it.y), it) } }
	val selection = remember(state.selectedLayerIds, state.selectedLayerId, snapshot) { textureSelection(state, snapshot) }
	val selected = remember(selection) { selection.toSet() }
	val meshes = rememberMeshes(state, snapshot, page)
	// Gestures edit the session, so nothing holds them back but a whole rebuild; layout commands wait for texture jobs too.
	val busy = state.isAnalyzing || state.isGenerating
	val layoutBusy = busy || texture.busy
	// While the session holds changes, commands that would lay the atlas out anew wait for it to be applied or discarded.
	val sessionOpen = texture.session.isNotEmpty()

	// All high-frequency camera, hover and gesture state lives in AtlasLiveState off Compose snapshot state so
	// pan, zoom, hover and drags never recompose AtlasPageCanvas or replay the window's Compose Picture.
	val live = remember { AtlasLiveState() }
	remember(page, snapshot) { live.syncPageAndSnapshot(page, snapshot, gpu) }
	androidx.compose.runtime.LaunchedEffect(texture.busy) { live.notifyChange(gpu) }
	var menu by remember { mutableStateOf<AtlasMenu?>(null) }
	val canvasOriginState = remember { mutableStateOf(Offset.Zero) }
	val focusRequester = remember { FocusRequester() }

	val currentGpu by rememberUpdatedState(gpu)
	val currentSnapshot by rememberUpdatedState(snapshot)
	val currentTiles by rememberUpdatedState(tiles)
	val currentSelected by rememberUpdatedState(selected)
	val currentSelection by rememberUpdatedState(selection)
	val currentBusy by rememberUpdatedState(busy)
	val currentSessionOpen by rememberUpdatedState(sessionOpen)
	val currentKeymap by rememberUpdatedState(state.keymap)
	val currentKeyCapture by rememberUpdatedState(state.keyCapture)
	val currentPageWidth by rememberUpdatedState(pageInfo.width)
	val currentPageHeight by rememberUpdatedState(pageInfo.height)
	// The edit canvas's transform box, in dp: corners scale the density, the grip and the corners' outsides turn the tile.
	val handles = TransformHandles(edges = false, unit = LocalDensity.current.density)
	val currentHandles by rememberUpdatedState(handles)

	fun currentTransform(): PageTransform = live.transform(currentPageWidth, currentPageHeight)

	fun hit(point: Offset): WorkspaceAtlasTile? {
		val at = currentTransform().toPage(point)
		// Smaller tiles first: a tile nested in a larger one's padding stays reachable. A turned tile is hit inside its turn.
		return currentTiles.filter { TileFrame.of(it).contains(at.x, at.y) }.minByOrNull { it.width.toLong() * it.height }
	}

	/** The selected tile whose handle is under [point], with that handle. */
	fun hitGrip(point: Offset): Pair<WorkspaceAtlasTile, BoundingHandle>? {
		val transform = currentTransform()
		val anchors = live.anchors
		val h = currentHandles
		for (tile in currentTiles) {
			if (tile.layerId !in currentSelected) continue
			val handle = io.github.psd2live.ui.transformRingAt(point, boxOf(TileFrame.of(tile), transform, anchors[tile.layerId]), h)
			if (handle != BoundingHandle.NONE) return tile to handle
		}
		return null
	}

	fun refreshCursor() {
		val ptr = live.pointer
		val densityDrag = live.densityDrag
		val cursor = atlasCursor(
			panning = live.panFrom != null || live.zoomDrag != null,
			space = live.space,
			moving = live.tileDrag != null,
			boxing = live.marquee != null,
			grip = (densityDrag?.let { d -> d.handle to (currentTiles.firstOrNull { it.layerId == d.primary }?.rotation ?: 0f) })
				?: live.turnDrag?.let { BoundingHandle.ROTATE to 0f }
				?: live.anchorDrag?.let { BoundingHandle.ANCHOR to 0f }
				?: ptr?.takeIf { !currentBusy }?.let { at -> hitGrip(at)?.let { (tile, handle) -> handle to tile.rotation } },
			overTile = ptr?.let { hit(it) } != null,
		)
		live.setCursor(cursor)
	}

	SideEffect { refreshCursor() }

	/** Zooms so [rect] (page pixels) fills the view, centred. Reads the view and page as they are now. */
	fun frame(rect: Rect) {
		val vs = live.viewSize
		if (vs.width <= 0 || rect.width <= 0f || rect.height <= 0f) return
		val pw = currentPageWidth; val ph = currentPageHeight
		val fit = min((vs.width - ATLAS_PAGE_MARGIN * 2) / pw, (vs.height - ATLAS_PAGE_MARGIN * 2) / ph).coerceAtLeast(1e-4f)
		val target = min((vs.width - ATLAS_PAGE_MARGIN * 4) / rect.width, (vs.height - ATLAS_PAGE_MARGIN * 4) / rect.height)
		val nextZoom = (target / fit).coerceIn(CanvasNavigation.MIN_ZOOM.toFloat(), CanvasNavigation.MAX_ZOOM.toFloat())
		val nextScale = fit * nextZoom
		live.zoom = nextZoom
		live.pan = Offset(
			vs.width / 2f - rect.center.x * nextScale - (vs.width - pw * nextScale) / 2f,
			vs.height / 2f - rect.center.y * nextScale - (vs.height - ph * nextScale) / 2f,
		)
		live.notifyChange(currentGpu)
		refreshCursor()
	}
	fun bounds(tile: WorkspaceAtlasTile): Rect =
		TileTurn.bounds(tile.x.toFloat(), tile.y.toFloat(), tile.width.toFloat(), tile.height.toFloat(), tile.rotation).let { Rect(it[0], it[1], it[2], it[3]) }
	fun resetView() {
		live.zoom = 1f
		live.pan = Offset.Zero
		live.notifyChange(currentGpu)
		refreshCursor()
	}
	fun frameSelection() {
		val chosen = currentTiles.filter { it.layerId in currentSelected }.map(::bounds)
		if (chosen.isEmpty()) { resetView(); return }
		frame(Rect(chosen.minOf { it.left }, chosen.minOf { it.top }, chosen.maxOf { it.right }, chosen.maxOf { it.bottom }))
	}

	// Zooms by [wheelDelta] notches (negative zooms in), keeping the texel under [at] where it was.
	fun zoomAbout(at: Offset, wheelDelta: Float) {
		val pw = currentPageWidth; val ph = currentPageHeight
		val before = live.transform(pw, ph).toPage(at)
		val next = CanvasNavigation.wheelZoom(live.zoom.toDouble(), wheelDelta).toFloat()
		live.zoom = next
		val nextScale = live.fitScale(pw, ph) * next
		val vs = live.viewSize
		val left = (vs.width - pw * nextScale) / 2f
		val top = (vs.height - ph * nextScale) / 2f
		live.pan = Offset(at.x - left - before.x * nextScale, at.y - top - before.y * nextScale)
		live.notifyChange(currentGpu)
		refreshCursor()
	}

	// The canvas commands the page answers, from a key, a wheel notch or a button click. False lets the input through.
	fun runAtlasCommand(action: ShortcutAction?): Boolean = when (action) {
		ShortcutAction.CANCEL -> {
			if (live.hasActiveGesture()) {
				live.clearActiveGestures(currentGpu)
				refreshCursor()
			} else {
				vm.selectLayer(null)
			}
			true
		}
		// Confirming applies the session, as a paint session commits.
		ShortcutAction.FINISH_PATH -> if (currentSessionOpen) { vm.applyTextureSession(); true } else false
		ShortcutAction.FRAME_VIEW -> { frameSelection(); true }
		ShortcutAction.RESET_CAMERA -> { resetView(); true }
		ShortcutAction.SELECT_ALL -> { vm.selectLayers(currentTiles.map { it.layerId }); true }
		else -> false
	}

	Box(
		Modifier
			.fillMaxSize()
			.onSizeChanged { live.setViewSize(it, currentGpu) }
			.onGloballyPositioned { coords ->
				val pos = coords.positionInWindow()
				if (pos != canvasOriginState.value) canvasOriginState.value = pos
				AtlasPageProbe.origin = pos
			}
			.focusRequester(focusRequester)
			.onKeyEvent { event ->
				if (currentKeyCapture != null) return@onKeyEvent false
				if (event.key == Key.Spacebar) {
					val down = event.type == KeyEventType.KeyDown
					if (live.space != down) {
						live.space = down
						refreshCursor()
					}
					return@onKeyEvent true
				}
				if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
				runAtlasCommand(currentKeymap.match(event, ShortcutScope.CANVAS))
			}
			.focusable()
			.onPointerEvent(PointerEventType.Scroll) { event ->
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
				val notch = wheelBindingOf(change.scrollDelta, event.keyboardModifiers)
				if (currentKeyCapture == null && runAtlasCommand(currentKeymap.mouseCommand(notch, ShortcutScope.CANVAS))) {
					change.consume()
					return@onPointerEvent
				}
				// Compose turns Shift + wheel into a horizontal scroll; it zooms the same.
				val delta = if (change.scrollDelta.y != 0f) change.scrollDelta.y else change.scrollDelta.x
				if (delta == 0f) return@onPointerEvent
				zoomAbout(change.position, delta)
				change.consume()
			}
			// The pan gesture (or Space with the primary button) pans, the zoom gesture zooms and the right button
			// opens the menu. Like the edit canvas, these are read from the raw press, move and release events: a
			// gesture's awaitFirstDown does not see a press of another button than the primary one.
			.onPointerEvent(PointerEventType.Press) { event ->
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
				focusRequester.requestFocus()
				val pressed = buttonBindingOf(event.button, event.keyboardModifiers)
				val gesture = if (currentKeyCapture == null) currentKeymap.gesture(pressed) else null
				if (CanvasNavigation.pans(gesture, event.button, live.space)) {
					live.panFrom = change.position
					live.panButton = event.button
					refreshCursor()
					change.consume()
				} else if (gesture == ShortcutAction.ZOOM_DRAG) {
					live.zoomDrag = change.position to change.position.y
					live.panButton = event.button
					refreshCursor()
					change.consume()
				} else if (currentKeyCapture == null && runAtlasCommand(currentKeymap.mouseCommand(pressed, ShortcutScope.CANVAS))) {
					change.consume()
				} else if (event.button == PointerButton.Secondary) {
					val tile = hit(change.position)
					if (tile != null && tile.layerId !in currentSelected) vm.selectLayer(tile.layerId)
					menu = AtlasMenu(change.position, tile?.layerId)
					change.consume()
				}
			}
			.onPointerEvent(PointerEventType.Move) { event ->
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
				live.pointer = change.position
				live.zoomDrag?.let { (anchor, lastY) ->
					// Up zooms in, as the wheel turned away does.
					zoomAbout(anchor, (change.position.y - lastY) / (24f * density))
					live.zoomDrag = anchor to change.position.y
					change.consume()
					return@onPointerEvent
				}
				val from = live.panFrom
				if (from != null) {
					live.pan += change.position - from
					live.panFrom = change.position
					live.notifyChange(currentGpu)
					change.consume()
					return@onPointerEvent
				}
				val nextHover = hit(change.position)?.layerId
				val hoverChanged = nextHover != live.hovered
				live.hovered = nextHover
				if (hoverChanged || currentSelected.isNotEmpty()) {
					live.notifyChange(currentGpu)
				}
				refreshCursor()
			}
			.onPointerEvent(PointerEventType.Release) { event ->
				if ((live.panFrom != null || live.zoomDrag != null) && (event.button == live.panButton || !event.buttons.areAnyPressed)) {
					live.panFrom = null
					live.zoomDrag = null
					live.panButton = null
					refreshCursor()
				}
			}
			.onPointerEvent(PointerEventType.Exit) {
				val changed = live.hovered != null || (live.pointer != null && currentSelected.isNotEmpty())
				live.hovered = null
				live.pointer = null
				if (changed) live.notifyChange(currentGpu)
				refreshCursor()
			}
			.pointerInput(page, pageInfo.width, pageInfo.height) {
				awaitEachGesture {
					val down = awaitFirstDown(requireUnconsumed = false)
					val event = currentEvent
					focusRequester.requestFocus()
					// Panning and the menu belong to the press handler above.
					val gesture = currentKeymap.gesture(buttonBindingOf(event.button, event.keyboardModifiers))
					if (live.panFrom != null || live.zoomDrag != null || gesture != null || CanvasNavigation.pans(gesture, event.button, live.space) ||
						event.button == PointerButton.Secondary) return@awaitEachGesture
					if (event.button != null && event.button != PointerButton.Primary) return@awaitEachGesture
					val select = CanvasNavigation.selectMode(event.keyboardModifiers)
					val snapshotAtStart = currentSnapshot

					val handle = if (select == CanvasNavigation.SelectMode.REPLACE && !currentBusy) hitGrip(down.position) else null
					// The anchor: dragged, it moves, snapping to the centre, the corners and the edges' middles.
					if (handle != null && handle.second == BoundingHandle.ANCHOR) {
						val tile = handle.first
						val box = boxOf(TileFrame.of(tile), currentTransform(), live.anchors[tile.layerId])
						live.anchorDrag = tile.layerId
						live.notifyChange(currentGpu)
						refreshCursor()
						while (true) {
							val move = awaitPointerEvent()
							val change = move.changes.firstOrNull { it.id == down.id } ?: break
							if (!change.pressed || !move.buttons.isPrimaryPressed) break
							val uv = box.anchorDraggedTo(change.position, currentHandles.unit)
							val nextAnchors = if (uv == null) live.anchors - tile.layerId else live.anchors + (tile.layerId to uv)
							if (nextAnchors != live.anchors) {
								live.anchors = nextAnchors
								live.notifyChange(currentGpu)
							}
							change.consume()
						}
						live.anchorDrag = null
						live.notifyChange(currentGpu)
						refreshCursor()
						return@awaitEachGesture
					}
					// The turn grip, or just outside a corner: the tile turns about its anchor with the pointer, freely;
					// Shift steps by 15 degrees.
					if (handle != null && handle.second == BoundingHandle.ROTATE) {
						val tile = handle.first
						val frame = TileFrame.of(tile)
						val uv = live.anchors[tile.layerId] ?: Offset(0.5f, 0.5f)
						val anchor = frame.toPage(uv.x * frame.width, uv.y * frame.height).let { Offset(it[0], it[1]) }
						val pressed = currentTransform().toPage(down.position)
						var drag = TurnDrag(tile.layerId, tile.rotation, tile.x, tile.y)
						live.turnDrag = drag
						live.notifyChange(currentGpu)
						refreshCursor()
						while (true) {
							val move = awaitPointerEvent()
							val change = move.changes.firstOrNull { it.id == down.id } ?: break
							if (!change.pressed || !move.buttons.isPrimaryPressed) break
							var rotation = io.github.psd2live.document.normalizedRotation(tile.rotation + turnDegrees(anchor, pressed, currentTransform().toPage(change.position), false))
							if (move.keyboardModifiers.isShiftPressed) rotation = io.github.psd2live.document.normalizedRotation(Math.round(rotation / 15f) * 15f)
							val turned = turnedTile(tile, anchor, rotation)
							drag = drag.copy(rotation = rotation, x = turned.x, y = turned.y,
								collides = vm.texturePlacementCollides(snapshotAtStart, mapOf(tile.layerId to turned)))
							live.turnDrag = drag
							live.notifyChange(currentGpu)
							change.consume()
						}
						live.turnDrag = null
						live.notifyChange(currentGpu)
						refreshCursor()
						if (drag.rotation != tile.rotation || drag.x != tile.x || drag.y != tile.y) {
							vm.placeTextureTiles(snapshotAtStart, mapOf(tile.layerId to tile.copy(x = drag.x, y = drag.y, rotation = drag.rotation)), "texture.rotate.collides")
						}
						return@awaitEachGesture
					}
					// A selected tile's corner: scale the selection's density, the grabbed tile about its opposite corner -
					// or with Alt about its anchor.
					if (handle != null) {
						val (tile, corner) = handle
						val frameAtStart = TileFrame.of(tile)
						val (grip, opposite) = cornerPoints(corner, frameAtStart.width, frameAtStart.height)
						val uv = live.anchors[tile.layerId] ?: Offset(0.5f, 0.5f)
						val anchorPoint = Offset(uv.x * frameAtStart.width, uv.y * frameAtStart.height)
						fun page(point: Offset) = frameAtStart.toPage(point.x, point.y).let { Offset(it[0], it[1]) }
						val primaryDensity = vm.shownTextureDensity(snapshotAtStart, tile.layerId)
						var drag = DensityDrag(currentSelection, tile.layerId, opposite, corner, 1f)
						live.densityDrag = drag
						live.notifyChange(currentGpu)
						refreshCursor()
						while (true) {
							val move = awaitPointerEvent()
							val change = move.changes.firstOrNull { it.id == down.id } ?: break
							if (!change.pressed || !move.buttons.isPrimaryPressed) break
							// The point that stays; an anchor on the grabbed corner itself leaves nothing to scale from.
							val fixed = if (move.keyboardModifiers.isAltPressed && (page(anchorPoint) - page(grip)).getDistance() > 1e-3f) anchorPoint else opposite
							val start = (page(grip) - page(fixed)).getDistance()
							val distance = (currentTransform().toPage(change.position) - page(fixed)).getDistance()
							val density = TextureDensity.dragged(primaryDensity, start, distance)
							drag = drag.copy(anchor = fixed, factor = density / primaryDensity)
							val placed = currentTiles.filter { it.layerId in drag.layerIds }.associate { it.layerId to scaledTile(it, drag) }
							drag = drag.copy(collides = vm.texturePlacementCollides(snapshotAtStart, placed))
							live.densityDrag = drag
							live.notifyChange(currentGpu)
							change.consume()
						}
						live.densityDrag = null
						live.notifyChange(currentGpu)
						refreshCursor()
						if (drag.factor != 1f) {
							// Each tile at the size and spot its preview showed, its density scaled alike.
							val placed = currentTiles.filter { it.layerId in drag.layerIds }.associate { t ->
								t.layerId to scaledTile(t, drag).copy(density = TextureDensity.clamp(vm.shownTextureDensity(snapshotAtStart, t.layerId) * drag.factor))
							}
							vm.placeTextureTiles(snapshotAtStart, placed)
						}
						return@awaitEachGesture
					}

					val tile = hit(down.position)
					if (tile == null) {
						// Empty page: a selection box, or a click that clears the selection.
						var box: Rect? = null
						while (true) {
							val move = awaitPointerEvent()
							val change = move.changes.firstOrNull { it.id == down.id } ?: break
							if (!change.pressed || !move.buttons.isPrimaryPressed) break
							if (box == null && (change.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
							val firstBox = box == null
							box = Rect(Offset(min(down.position.x, change.position.x), min(down.position.y, change.position.y)),
								Offset(max(down.position.x, change.position.x), max(down.position.y, change.position.y)))
							live.marquee = box
							live.notifyChange(currentGpu)
							if (firstBox) refreshCursor()
							change.consume()
						}
						if (live.marquee != null) {
							live.marquee = null
							live.notifyChange(currentGpu)
							refreshCursor()
						}
						if (box == null) {
							if (select == CanvasNavigation.SelectMode.REPLACE) vm.selectLayer(null)
						} else {
							val transform = currentTransform()
							val from = transform.toPage(box.topLeft); val to = transform.toPage(box.bottomRight)
							val inside = currentTiles.filter { t -> bounds(t).let { it.left < to.x && it.right > from.x && it.top < to.y && it.bottom > from.y } }
							val ids = inside.map { it.layerId }
							when (select) {
								CanvasNavigation.SelectMode.REPLACE -> vm.selectLayers(ids)
								CanvasNavigation.SelectMode.ADD -> vm.selectLayers(ids, additive = true)
								CanvasNavigation.SelectMode.SUBTRACT -> vm.deselectLayers(ids)
							}
						}
						return@awaitEachGesture
					}

					val wasSelected = tile.layerId in currentSelected
					when {
						select == CanvasNavigation.SelectMode.SUBTRACT -> vm.selectLayer(tile.layerId, subtractive = true)
						select == CanvasNavigation.SelectMode.ADD -> vm.selectLayer(tile.layerId, additive = true)
						!wasSelected -> vm.selectLayer(tile.layerId)
					}
					val start = currentTransform().toPage(down.position)
					var dragging = false
					while (true) {
						val move = awaitPointerEvent()
						val change = move.changes.firstOrNull { it.id == down.id } ?: break
						if (!change.pressed || !move.buttons.isPrimaryPressed) break
						val distance = (change.position - down.position).getDistance()
						if (!dragging && (distance < viewConfiguration.touchSlop || currentBusy || select == CanvasNavigation.SelectMode.SUBTRACT)) continue
						val startedDrag = !dragging
						dragging = true
						val at = currentTransform().toPage(change.position)
						live.tileDrag = vm.draggedTextureTile(snapshotAtStart, tile.layerId, tile.x + at.x - start.x, tile.y + at.y - start.y)
						live.notifyChange(currentGpu)
						if (startedDrag) refreshCursor()
						change.consume()
					}
					val dropped = live.tileDrag
					if (dropped != null) {
						live.tileDrag = null
						live.notifyChange(currentGpu)
						refreshCursor()
					}
					if (dragging && dropped != null) {
						vm.moveTextureTile(snapshotAtStart, dropped)
						live.lastClick = null
					} else {
						// A plain click on a tile of a larger selection keeps only that tile, once the press is a click.
						if (wasSelected && select == CanvasNavigation.SelectMode.REPLACE && currentSelected.size > 1) vm.selectLayer(tile.layerId)
						val now = System.currentTimeMillis()
						val previous = live.lastClick
						if (previous != null && previous.first == tile.layerId && now - previous.second < 350L) {
							frame(bounds(tile))
							live.lastClick = null
						} else live.lastClick = tile.layerId to now
					}
				}
			},
	) {
		CompositedCanvas(
			modifier = Modifier.fillMaxSize(),
			gpu = gpu,
			viewId = "$renderKey/page",
			enabled = atlasComposited,
			origin = canvasOriginState,
			order = 0,
			clear = true,
			layer = renderKey,
			liveVersion = { live.version + AtlasLiveDensityPreview.version(vm) },
		) {
			// Read placement origin so a dock move invalidates the recorded picture; read fallback ticks (only
			// written when not compositing) so software/headless draws still update on live camera/drag changes.
			canvasOriginState.value.x
			live.fallbackTick.value
			AtlasLiveDensityPreview.readFallbackTick(vm)

			val drawnSize = IntSize(size.width.toInt(), size.height.toInt())
			if (live.viewSize != drawnSize) live.viewSize = drawnSize
			val transform = live.transform(pageInfo.width, pageInfo.height)
			AtlasPageProbe.camera = floatArrayOf(transform.left, transform.top, transform.scale)
			val pageRect = transform.rect(0f, 0f, pageInfo.width.toFloat(), pageInfo.height.toFloat())
			val draft = live.tileDrag?.takeIf { it.page == page }
			val scaling = live.densityDrag
			val turning = live.turnDrag
			val hovered = live.hovered
			val pointer = live.pointer
			val anchorDrag = live.anchorDrag
			val anchors = live.anchors
			val marquee = live.marquee
			val previewed = AtlasLiveDensityPreview.factors(vm).ifEmpty { texture.densityPreview }
			/** Where [tile] shows while a gesture moves, scales or turns it; null where it stands. */
			fun moved(tile: WorkspaceAtlasTile): TileFrame? {
				if (draft?.layerId == tile.layerId) return TileFrame.of(tile.copy(x = draft.x, y = draft.y))
				if (turning?.layerId == tile.layerId) return TileFrame.of(tile.copy(x = turning.x, y = turning.y, rotation = turning.rotation))
				// The inspector's density slider: each tile grows or shrinks from its top left.
				previewed[tile.layerId]?.takeIf { it != 1f && scaling == null }?.let { factor ->
					return TileFrame(tile.x.toFloat(), tile.y.toFloat(), tile.width * factor, tile.height * factor, tile.rotation)
				}
				if (scaling == null || tile.layerId !in scaling.layerIds) return null
				return TileFrame.of(scaledTile(tile, scaling))
			}
			/** Whether [tile]'s gesture would meet another tile's meshes, so its release changes nothing. */
			fun refused(tile: WorkspaceAtlasTile) = (draft?.layerId == tile.layerId && draft.collides) ||
				(scaling?.collides == true && tile.layerId in scaling.layerIds) || (turning?.layerId == tile.layerId && turning.collides)
			/** [frame]'s outline in the view, through its turn, reusing [AtlasLiveState.scratchOutline]. */
			fun outline(frame: TileFrame): Path = live.scratchOutline.apply {
				reset()
				val c = frame.corners()
				for (k in 0..3) transform.toView(c[k * 2], c[k * 2 + 1]).let { if (k == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) }
				close()
			}
			val filter = if (transform.scale >= 2f) FilterQuality.None else FilterQuality.Low
			/** Draws [tile]'s pixels into [frame], in page pixels, inside [mask]. */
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
			// Clear the composited hole background to match AtlasPageView's windowBackground outside pageRect.
			drawRect(colors.windowBackground)
			clipRect {
				drawChecker(pageRect, colors.checkerLight, colors.checkerDark)
				val art = if (texture.heatmap) 0.45f else 1f
				if (tiles.any { moved(it) != null }) AtlasPageProbe.liftedDraws.incrementAndGet()
				if (gpuReady) {
					val w = size.width.toInt(); val h = size.height.toInt()
					val viewport = CanvasViewport(transform.scale.toDouble(), transform.left.toDouble(), transform.top.toDouble(),
						pageInfo.width.toFloat(), pageInfo.height.toFloat())
					val liftedKey = tiles.mapNotNull { tile -> moved(tile)?.let { tile.layerId to it } }
					// Drawn here, in the window's Skia context, for this very frame: no queue, no read-back, no reprojection.
					CanvasGpu.draw(awtWindow, renderKey, listOf(snapshot, page, w, h, viewport, texture.showPage, texture.heatmap, texture.showMeshes, meshes,
						selected, liftedKey, tiles, colors.accent, colors.textPrimary, rawPageRaster)) {
						live.overlayCache.scene(AtlasSceneInput(snapshot, tiles, w, h, viewport, texture.showPage, texture.heatmap,
							meshes?.takeIf { texture.showMeshes }, maskCells, selected,
							colors.textPrimary.copy(alpha = 0.35f).toArgb(), colors.accent.copy(alpha = 0.9f).toArgb(), rawPageRaster), ::moved)
							.also { if (liftedKey.isNotEmpty()) AtlasPageProbe.liftedGpuFrames.incrementAndGet() }
					}?.let { drawGpuFrame(it) }
				} else withTransform({ translate(transform.left, transform.top); scale(transform.scale, transform.scale, Offset.Zero) }) {
					if (texture.showPage) {
						if (tiles.isEmpty()) {
							rawPageBitmap?.let { drawImage(it, dstSize = IntSize(pageInfo.width, pageInfo.height), alpha = art, filterQuality = filter) }
						} else {
							for (tile in tiles) if (moved(tile) == null) tilePixels(tile, TileFrame.of(tile), art, masks[tile.layerId])
						}
					}
				}
				drawRect(colors.border, pageRect.topLeft, pageRect.size, style = Stroke(1f))
				for (tile in tiles) {
					val lifted = moved(tile)
					val path = outline(TileFrame.of(tile))
					if (texture.heatmap && lifted == null && !gpuReady) drawPath(path, heatColor(TextureDensity.heat(snapshot.texelsPerCanvasUnit(tile))).copy(alpha = 0.55f))
					val isSelected = tile.layerId in selected
					val isHovered = tile.layerId == hovered
					if (lifted != null) {
						// Where the tile was: a ghost frame.
						drawPath(path, colors.textMuted.copy(alpha = 0.6f), style = Stroke(1f, pathEffect = DASH_GHOST))
						continue
					}
					// A tile the session changed, not yet applied, wears the session colour.
					val inSession = tile.layerId in texture.session
					if (texture.showOutlines || isSelected || isHovered || inSession) {
						val color = when {
							isSelected -> colors.accent
							isHovered -> colors.textPrimary
							inSession -> colors.highlight
							else -> colors.textMuted.copy(alpha = 0.7f)
						}
						// A tile arranged by its meshes may share its rectangle; the dotted frame says so.
						drawPath(path, color, style = Stroke(if (isSelected) 2f else 1f,
							pathEffect = if (tile.shaped && !isSelected && !inSession) DASH_SHAPED else null))
					}
					val rect = bounds(tile).let { transform.rect(it.left, it.top, it.width, it.height) }
					val badge = (6.dp.toPx()).coerceAtMost(min(rect.width, rect.height) / 2.5f)
					if (tile.locked && badge >= 3f) {
						drawRoundRect(colors.highlight, Offset(rect.right - badge * 1.25f, rect.top + badge * 0.25f), Size(badge, badge),
							androidx.compose.ui.geometry.CornerRadius(badge / 4f))
					}
					// The handles of a selected tile, the edit canvas's own transform box: density grips at the corners,
					// the turn grip off the top edge and the anchor, all through the tile's turn.
					if (isSelected && draft == null && scaling == null && turning == null && !busy) {
						val over = pointer?.let { hitGrip(it) }?.takeIf { it.first.layerId == tile.layerId }?.second
						drawTransformBox(boxOf(TileFrame.of(tile), transform, anchors[tile.layerId]),
							if (anchorDrag == tile.layerId) BoundingHandle.ANCHOR else over ?: BoundingHandle.NONE, colors, handles, outline = false, pointer = pointer)
					}
				}
				if (texture.showMeshes && meshes != null && !gpuReady) {
					// The wireframes are in page pixels; one transform draws them all as hairlines - a zero-width stroke,
					// one device pixel at any scale, which Skia draws without outlining a stroke.
					withTransform({ translate(transform.left, transform.top); scale(transform.scale, transform.scale, Offset.Zero) }) {
						for (tile in tiles) {
							val path = meshes.paths[tile.layerId] ?: continue
							val chosen = tile.layerId in selected
							val lifted = moved(tile)
							// The wireframe is where the committed tile is; the session or a gesture takes it along with the tile.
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
				// The lifted tiles, live: their pixels where the gesture puts them, over everything they pass.
				for (tile in tiles) {
					val at = moved(tile) ?: continue
					if (texture.showPage && !gpuReady) withTransform({ translate(transform.left, transform.top); scale(transform.scale, transform.scale, Offset.Zero) }) {
						tilePixels(tile, at, 1f, null)
					}
					val path = outline(at)
					// Where the tiles' meshes would meet another's, the release changes nothing: red says so beforehand.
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

		// Isolated cursor surface under the floating chrome so cursor changes never recompose AtlasPageCanvas.
		AtlasCursorHost(live.cursorState)

		// Top left: arranging, as the edit canvas's mode bar - the one-shot Arrange with its options, the automatic
		// mode, and the pages.
		// The session bar drops in between the two top bars, so it learns how wide they are.
		var arrangeBarWidth by remember { mutableStateOf(0) }
		var budgetBarWidth by remember { mutableStateOf(0) }
		FloatingBar(Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 8.dp).onSizeChanged { arrangeBarWidth = it.width }) {
			var arrangeMenu by remember { mutableStateOf(false) }
			Box {
				AccentSplitButton(
					label = tr("texture.atlas.arrange"),
					icon = { if (texture.arrangeByMesh) IconArrangeMesh(it) else IconArrangeRect(it) },
					onClick = { vm.arrangeAtlas(snapshot, selection) },
					open = arrangeMenu,
					onMenu = { arrangeMenu = !arrangeMenu },
					enabled = !layoutBusy && !sessionOpen,
					tooltip = tr(if (sessionOpen) "texture.session.pending" else if (texture.busy) "texture.atlas.arranging" else "texture.atlas.arrangeHint"),
					menuTooltip = tr("texture.atlas.arrangeMenu"),
				)
				// The menu holds only how the next Arrange works - a choice of method and of scope; the button runs it.
				FloatingMenu(arrangeMenu, { arrangeMenu = false }, width = 270.dp) {
					FloatingMenuSection(tr("texture.atlas.arrangeMethod"))
					FloatingMenuRadio(tr("texture.atlas.arrangeByMesh"), texture.arrangeByMesh,
						{ vm.setTextureArrangeOptions(true, texture.arrangeSelectionOnly) }, hint = tr("texture.atlas.arrangeMeshHint"),
						icon = { IconArrangeMesh(it) })
					FloatingMenuRadio(tr("texture.atlas.arrangeByRect"), !texture.arrangeByMesh,
						{ vm.setTextureArrangeOptions(false, texture.arrangeSelectionOnly) }, hint = tr("texture.atlas.arrangeRectHint"),
						icon = { IconArrangeRect(it) })
					FloatingMenuDivider()
					FloatingMenuSection(tr("texture.atlas.arrangeScope"))
					FloatingMenuRadio(tr("texture.atlas.arrangeAll"), !texture.arrangeSelectionOnly,
						{ vm.setTextureArrangeOptions(texture.arrangeByMesh, false) }, hint = tr("texture.atlas.arrangeAllHint"),
						icon = { IconAtlasPages(it) })
					FloatingMenuRadio(tr("texture.atlas.arrangeSelection"), texture.arrangeSelectionOnly,
						{ vm.setTextureArrangeOptions(texture.arrangeByMesh, true) }, hint = tr("texture.atlas.arrangeSelectionHint"),
						icon = { IconArrangeSelection(it) })
				}
			}
			BarDivider()
			// The automatic arrangement is a mode, so a chip that stays lit while it is on; Arrange is one action that
			// keeps its result.
			BarChip(tr("texture.atlas.auto"), atlas.auto, { vm.setAtlasAuto(snapshot, !atlas.auto) }, enabled = !layoutBusy && !sessionOpen,
				tooltip = tr(if (sessionOpen) "texture.session.pending" else "texture.atlas.autoHint"), icon = { IconArrangeAuto(it) })
			if (atlas.pages.size > 1) {
				BarDivider()
				if (atlas.pages.size <= 8) {
					for (info in atlas.pages) {
						BarChip("${info.index + 1}", info.index == page, { vm.setTexturePage(info.index) },
							tooltip = tr("texture.atlas.page", info.index + 1, info.width, info.height, info.tileCount, "%.0f".format(info.occupancy * 100f)))
					}
				} else {
					var pageMenu by remember { mutableStateOf(false) }
					Box {
						BarChip("${page + 1} / ${atlas.pages.size}", false, { pageMenu = !pageMenu }, chevron = true, open = pageMenu,
							tooltip = tr("texture.atlas.page", page + 1, pageInfo.width, pageInfo.height, pageInfo.tileCount, "%.0f".format(pageInfo.occupancy * 100f)))
						FloatingMenu(pageMenu, { pageMenu = false }, width = 220.dp) {
							for (info in atlas.pages) {
								FloatingMenuRow(
									label = tr("texture.atlas.pageShort", info.index + 1),
									onClick = { pageMenu = false; vm.setTexturePage(info.index) },
									selected = info.index == page,
									trailing = "${info.width}×${info.height} · ${info.tileCount}",
								)
							}
						}
					}
				}
			}
		}

		// Top right: the budget.
		FloatingBar(Modifier.align(Alignment.TopEnd).padding(end = 8.dp, top = 8.dp).onSizeChanged { budgetBarWidth = it.width }) {
			var budgetMenu by remember { mutableStateOf(false) }
			Box {
				BarChip(tr("texture.atlas.budgetSummary", atlas.budget.pageSize, atlas.pages.size, atlas.budget.maxPages), false,
					{ budgetMenu = !budgetMenu }, tooltip = tr("texture.atlas.budget"), chevron = true, open = budgetMenu,
					icon = { IconAtlasPages(it) })
				FloatingMenu(budgetMenu, { budgetMenu = false }, width = 270.dp, alignment = Alignment.TopEnd) {
					FloatingMenuSection(tr("texture.atlas.budget"))
					Box(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) { AtlasBudgetControls(vm, snapshot, !layoutBusy && !sessionOpen, labelWidth = 96.dp) }
				}
			}
		}

		// Top centre: why the last command was refused, and meshes that outgrew their arranged footprint.
		val messages = (texture.error?.let { listOf(it to colors.error) }.orEmpty() +
			atlas.notices.map { it to colors.warning }).take(3)
		var dismissed by remember(snapshot.state) { mutableStateOf(false) }
		if (messages.isNotEmpty() && (!dismissed || texture.error != null)) {
			NoticeBanner(messages, onClose = { dismissed = true; vm.clearTextureError() },
				modifier = Modifier.align(Alignment.TopCenter).padding(top = 42.dp, start = 8.dp, end = 8.dp))
		}

		// Top centre: the edit session, in the bar the paint session shows - what it changed, step back, discard, apply.
		val density = LocalDensity.current
		SessionTopBar(
			visible = sessionOpen || texture.sessionRedo.isNotEmpty(),
			summary = tr("texture.session.changed", texture.session.size),
			badge = "${texture.session.size}",
			undo = SessionAction(tr("texture.session.undo"), vm::undoTextureSession, texture.sessionUndo.isNotEmpty(),
				withShortcut(tr("texture.session.undoHint"), state.keymap.labelFor(ShortcutAction.UNDO))),
			redo = SessionAction(tr("texture.session.redo"), vm::redoTextureSession, texture.sessionRedo.isNotEmpty(),
				withShortcut(tr("texture.session.redoHint"), state.keymap.labelFor(ShortcutAction.REDO))),
			discard = SessionAction(tr("texture.session.discard"), vm::discardTextureSession, sessionOpen, tr("texture.session.discardHint")),
			apply = SessionAction(tr("texture.session.apply"), vm::applyTextureSession, sessionOpen && !busy, tr("texture.session.applyHint")),
			startInset = with(density) { (arrangeBarWidth + 8.dp.roundToPx()).toDp() },
			endInset = with(density) { (budgetBarWidth + 8.dp.roundToPx()).toDp() },
		)

		// Bottom right: the display rail of the edit canvas, with the heat scale beside it while the heatmap shows.
		if (texture.heatmap) {
			Box(Modifier.align(Alignment.BottomEnd).padding(end = 50.dp, bottom = 8.dp).width(170.dp)
				.frostedGlass(RoundedCornerShape(6.dp), elevation = 2.dp, alpha = 0.82f)
				.padding(horizontal = 8.dp, vertical = 5.dp)) { HeatLegend() }
		}
		CanvasOptionsRail(Modifier.align(Alignment.BottomEnd).padding(end = 8.dp, bottom = 8.dp)) {
			RailToggle(tr("texture.atlas.showPage"), texture.showPage, { IconTextureView(tint = it) }) { vm.setTextureShowPage(!texture.showPage) }
			RailToggle(tr("texture.atlas.meshes"), texture.showMeshes, { IconMeshWireframe(tint = it) }) { vm.setTextureShowMeshes(!texture.showMeshes) }
			RailToggle(tr("texture.atlas.outlines"), texture.showOutlines, { IconTileOutlines(it) }) { vm.setTextureOutlines(!texture.showOutlines) }
			RailDivider()
			RailToggle(tr("texture.atlas.heatmap"), texture.heatmap, { IconHeatmap() }) { vm.setTextureHeatmap(!texture.heatmap) }
		}

		// Bottom left: what the pointer is over or the gesture is doing; otherwise the page at a glance.
		// Drawn through LiveCompositedHole so hover/zoom/drag updates never trigger Compose recomposition.
		AtlasStatusPill(
			live = live,
			snapshot = snapshot,
			tiles = tiles,
			page = page,
			pageWidth = pageInfo.width,
			pageHeight = pageInfo.height,
			busy = texture.busy,
			colors = colors,
			gpu = gpu,
			viewId = "$renderKey/status",
			composited = atlasComposited,
			modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
				.padding(start = 4.dp, bottom = 4.dp, end = if (texture.heatmap) 226.dp else 46.dp)
				.height(32.dp),
		)

		AtlasContextMenu(menu, { menu = null }, state, vm, snapshot, selection, layoutBusy, onFrame = ::frameSelection, onReset = ::resetView)
	}
}

/** Isolated hover-icon host so cursor changes recompose only this empty node instead of [AtlasPageCanvas]. */
@Composable
private fun AtlasCursorHost(cursorState: State<java.awt.Cursor>) {
	Spacer(Modifier.fillMaxSize().pointerHoverIcon(PointerIcon(cursorState.value)))
}

/**
 * Bottom-left frosted status pill rendered via [LiveCompositedHole] (order = 1 over the atlas canvas hole) so
 * live hover, zoom and drag text updates never invalidate Compose's cached window picture.
 */
@Composable
private fun AtlasStatusPill(
	live: AtlasLiveState,
	snapshot: TextureSnapshot,
	tiles: List<WorkspaceAtlasTile>,
	page: Int,
	pageWidth: Int,
	pageHeight: Int,
	busy: Boolean,
	colors: ToolColors,
	gpu: WindowGpu?,
	viewId: String,
	composited: Boolean,
	modifier: Modifier = Modifier,
) {
	val painter = remember { AtlasStatusPillPainter() }
	val currentSnapshot by rememberUpdatedState(snapshot)
	val currentTiles by rememberUpdatedState(tiles)
	val currentPage by rememberUpdatedState(page)
	val currentPageWidth by rememberUpdatedState(pageWidth)
	val currentPageHeight by rememberUpdatedState(pageHeight)
	val currentBusy by rememberUpdatedState(busy)
	val currentColors by rememberUpdatedState(colors)

	fun paintPill(canvas: org.jetbrains.skia.Canvas, width: Float, height: Float, density: Float, fontScale: Float) {
		val snap = currentSnapshot
		val p = currentPage.coerceIn(0, snap.atlas.pages.lastIndex)
		val scale = live.zoom * live.fitScale(currentPageWidth, currentPageHeight)
		val (text, warning) = statusText(snap, currentTiles, live.tileDrag, live.densityDrag, live.turnDrag, live.hovered, p, scale, currentBusy)
		painter.draw(canvas, width, height, density, fontScale, text, warning, currentColors)
	}

	LiveCompositedHole(
		modifier = modifier,
		gpu = gpu,
		viewId = viewId,
		enabled = composited,
		order = 1,
		clear = false,
		closeables = painter,
		onFallbackDraw = {
			live.fallbackTick.value
			drawIntoCanvas { canvas ->
				paintPill(canvas.nativeCanvas, size.width, size.height, density, fontScale)
			}
		},
		onSkiaDraw = { canvas, width, height, density, fontScale ->
			paintPill(canvas, width, height, density, fontScale)
		},
	)
}

/**
 * Skia painter for [AtlasStatusPill], matching Compose's `frostedGlass(RoundedCornerShape(6.dp), elevation = 2.dp,
 * alpha = 0.78f).padding(horizontal = 8.dp, vertical = 4.dp)` and `11.sp` caption text with cached [TextLine].
 */
private class AtlasStatusPillPainter : AutoCloseable {
	private val bgPaint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
	private val shadowPaint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
	private val textPaint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
	private var shadowMask: MaskFilter? = null
	private var shadowSigma = -1f
	private var font: Font? = null
	private var fontSizePx = -1f
	private var baselineOffset = 0f
	private var lineHeightPx = 0f

	private var cachedLine: TextLine? = null
	private var cachedRawText: String? = null
	private var cachedMaxTextW = -1f
	private var cachedLineWidth = 0f

	fun draw(
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		text: String,
		warning: Boolean,
		colors: ToolColors,
	) {
		val bleedPx = 4f * density
		val padH = 8f * density
		val padV = 4f * density
		val cornerR = 6f * density
		val maxPillW = (width - bleedPx * 2f).coerceAtLeast(0f)
		val maxTextW = (maxPillW - padH * 2f).coerceAtLeast(0f)
		if (maxPillW <= 1f || maxTextW <= 1f) return

		val f = ensureFont(11f * density * fontScale)
		val line = ensureTextLine(f, text, maxTextW)
		val pillW = min(maxPillW, cachedLineWidth + padH * 2f)
		val pillH = ceil(lineHeightPx + padV * 2f).coerceAtMost((height - bleedPx * 2f).coerceAtLeast(0f))
		val left = bleedPx
		val top = height - bleedPx - pillH

		// Drop shadow matching frostedGlass(elevation = 2.dp).
		val targetSigma = 1.6f * density
		if (shadowMask == null || abs(targetSigma - shadowSigma) > 0.05f) {
			shadowMask?.close()
			shadowMask = MaskFilter.makeBlur(FilterBlurMode.NORMAL, targetSigma)
			shadowSigma = targetSigma
			shadowPaint.maskFilter = shadowMask
		}
		shadowPaint.color = if (colors.isDark) 0x4A000000 else 0x1F1F2328
		canvas.drawRRect(RRect.makeXYWH(left, top + 0.9f * density, pillW, pillH, cornerR), shadowPaint)

		// Frosted glass pill surface matching FrostedGlass.kt (alpha = 0.78f dark, 0.86f light).
		val glassAlpha = if (colors.isDark) 0.78f else 0.86f
		bgPaint.color = colors.panelBackground.copy(alpha = glassAlpha).toSkiaArgb()
		canvas.drawRRect(RRect.makeXYWH(left, top, pillW, pillH, cornerR), bgPaint)

		// Status text.
		textPaint.color = (if (warning) colors.warning else colors.textPrimary).toSkiaArgb()
		val baselineY = top + pillH * 0.5f + baselineOffset
		canvas.save()
		canvas.clipRect(org.jetbrains.skia.Rect.makeXYWH(left + padH, top, (pillW - padH * 2f).coerceAtLeast(0f), pillH))
		canvas.drawTextLine(line, left + padH, baselineY, textPaint)
		canvas.restore()
	}

	private fun ensureFont(sizePx: Float): Font {
		val existing = font
		if (existing != null && abs(sizePx - fontSizePx) < 0.05f) return existing
		existing?.close()
		val created = Font(LiveSkiaFonts.uiTypeface, sizePx).apply {
			edging = FontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		val metrics = created.metrics
		baselineOffset = -(metrics.ascent + metrics.descent) * 0.5f
		lineHeightPx = (metrics.descent - metrics.ascent).coerceAtLeast(sizePx)
		font = created
		fontSizePx = sizePx
		cachedLine?.close()
		cachedLine = null
		cachedRawText = null
		return created
	}

	private fun ensureTextLine(f: Font, rawText: String, maxTextW: Float): TextLine {
		val existing = cachedLine
		if (existing != null && rawText == cachedRawText && abs(maxTextW - cachedMaxTextW) < 0.5f) {
			return existing
		}
		existing?.close()
		val full = TextLine.make(rawText, f)
		val chosen = if (full.width <= maxTextW + 0.5f || rawText.length <= 1) {
			full
		} else {
			full.close()
			ellipsize(f, rawText, maxTextW)
		}
		cachedLine = chosen
		cachedRawText = rawText
		cachedMaxTextW = maxTextW
		cachedLineWidth = chosen.width
		return chosen
	}

	private fun ellipsize(f: Font, rawText: String, maxTextW: Float): TextLine {
		var lo = 0
		var hi = rawText.length
		var best: TextLine? = null
		while (lo < hi) {
			val mid = (lo + hi + 1) ushr 1
			val candidate = TextLine.make(rawText.substring(0, mid) + "…", f)
			if (candidate.width <= maxTextW) {
				best?.close()
				best = candidate
				lo = mid
			} else {
				candidate.close()
				hi = mid - 1
			}
		}
		return best ?: TextLine.make("…", f)
	}

	override fun close() {
		cachedLine?.close()
		cachedLine = null
		shadowMask?.close()
		shadowMask = null
		font?.close()
		font = null
		bgPaint.close()
		shadowPaint.close()
		textPaint.close()
	}
}

/**
 * The pointer the atlas page shows, as the edit canvas picks its own ([io.github.psd2live.ui.CanvasEditor.activeCursor]):
 * move while panning or dragging a tile, the open hand while Space is held, a crosshair for a selection box, the
 * transform box's own pointer over a handle of a selected tile ([grip], with the tile's turn), and a hand over a tile
 * that can be picked or dragged.
 */
private fun atlasCursor(panning: Boolean, space: Boolean, moving: Boolean, boxing: Boolean, grip: Pair<BoundingHandle, Float>?,
                        overTile: Boolean): java.awt.Cursor {
	fun cursor(type: Int) = java.awt.Cursor.getPredefinedCursor(type)
	return when {
		panning || moving -> cursor(java.awt.Cursor.MOVE_CURSOR)
		space -> cursor(java.awt.Cursor.HAND_CURSOR)
		boxing -> cursor(java.awt.Cursor.CROSSHAIR_CURSOR)
		grip != null -> CanvasCursors.transform(grip.first, grip.second)
		overTile -> cursor(java.awt.Cursor.HAND_CURSOR)
		else -> java.awt.Cursor.getDefaultCursor()
	}
}

/** The status pill: the gesture, the tile under the pointer, or the page; true when it warns. */
private fun statusText(snapshot: TextureSnapshot, tiles: List<WorkspaceAtlasTile>, draft: TileDragDraft?, scaling: DensityDrag?,
                       turning: TurnDrag?, hovered: String?, page: Int, scale: Float, busy: Boolean = false): Pair<String, Boolean> {
	if (busy) return tr("texture.atlas.arranging") to false
	val zoom = "${Math.round(scale * 100f)}%"
	if (scaling != null) {
		val tile = tiles.firstOrNull { it.layerId == scaling.primary }
		val density = (tile?.density ?: 1f) * scaling.factor
		val perUnit = tile?.let { snapshot.texelsPerCanvasUnit(it) * scaling.factor }
		return tr("texture.atlas.scaling", multiplier(density), perUnit?.let(TextureDensity::format) ?: "-", scaling.layerIds.size) to scaling.collides
	}
	if (turning != null) return tr("texture.atlas.turning", "%.1f".format(turning.rotation)) to turning.collides
	val id = draft?.layerId ?: hovered
	val tile = id?.let { key -> tiles.firstOrNull { it.layerId == key } }
	if (id != null && tile != null) {
		val name = snapshot.layer(id)?.name ?: id
		val at = if (draft != null) "(${draft.x}, ${draft.y})" else "(${tile.x}, ${tile.y})"
		val info = tr("texture.atlas.tileInfo", name, tile.width, tile.height, at, TextureDensity.format(snapshot.texelsPerCanvasUnit(tile)))
		return (if (tile.rotation != 0f) info + "  ·  " + "%.1f°".format(tile.rotation) else info) to (draft?.collides == true)
	}
	val info = snapshot.atlas.pages[page]
	return (tr("texture.atlas.fit", "%.0f".format(snapshot.atlas.fit * 100f)) + "  ·  " +
		tr("texture.atlas.occupancy", snapshot.tiles(page).size, "%.0f".format(info.occupancy * 100f), info.width, info.height) +
		"  ·  " + zoom) to (snapshot.atlas.fit < 1f)
}

/** [text] with the shortcut [key] that does the same, when one is bound. */
private fun withShortcut(text: String, key: String?): String = if (key == null) text else tr("texture.session.withKey", text, key)

/**
 * The right-click menu: the selected tiles' texture commands, or the page's packing, export and view commands.
 * While an edit session is open, a line says why the commands that commit at once wait.
 */
@Composable
private fun AtlasContextMenu(
	menu: AtlasMenu?, onDismiss: () -> Unit, state: PSD2LiveState, vm: PSD2LiveViewModel, snapshot: TextureSnapshot,
	selection: List<String>, busy: Boolean, onFrame: () -> Unit, onReset: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val frameKey = state.keymap.labelFor(ShortcutAction.FRAME_VIEW)
	val resetKey = state.keymap.labelFor(ShortcutAction.RESET_CAMERA)
	val texture = state.textureWorkspace
	// Commands that commit at once wait for an open edit session to be applied or discarded.
	val sessionOpen = texture.session.isNotEmpty()
	TreeContextMenu(menu != null, onDismiss, clickOffset = menu?.at ?: Offset.Zero) {
		fun run(action: () -> Unit) { onDismiss(); action() }
		if (sessionOpen) {
			Text(tr("texture.session.pending"), style = typography.caption.copy(fontSize = 10.sp), color = colors.warning,
				modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
		}
		if (menu?.layerId != null && selection.isNotEmpty()) {
			val layers = selection.mapNotNull(snapshot::layer)
			val single = layers.singleOrNull()
			val shownTile = single?.tile?.shownAs(texture.shown)
			CompactMenuSection(when {
				single == null -> tr("texture.inspector.multiple", layers.size)
				shownTile != null -> "${single.name} · ${shownTile.width} × ${shownTile.height}"
				else -> single.name
			})
			// As the atlas shows them: the session's densities count.
			val densities = layers.map { vm.shownTextureDensity(snapshot, it.layerId) }
			CompactMenuItem(tr("texture.menu.density2x"), onClick = { run { vm.scaleTextureDensity(snapshot, selection, 2f) } },
				enabled = !busy && densities.any { it < TextureDensity.MAX })
			CompactMenuItem(tr("texture.menu.densityHalf"), onClick = { run { vm.scaleTextureDensity(snapshot, selection, 0.5f) } },
				enabled = !busy && densities.any { it > TextureDensity.MIN })
			CompactMenuItem(tr("texture.inspector.resetDensity"), onClick = { run { vm.setTextureDensity(snapshot, selection, null) } },
				enabled = !busy && densities.any { it != 1f })
			val turns = layers.mapNotNull { it.tile?.shownAs(texture.shown)?.rotation }
			CompactMenuItem(tr("texture.menu.rotate90"), onClick = { run { vm.turnTextureTiles(snapshot, selection) { it + 90f } } },
				enabled = !busy && turns.isNotEmpty())
			if (turns.any { it != 0f }) {
				CompactMenuItem(tr("texture.menu.resetRotation"), onClick = { run { vm.turnTextureTiles(snapshot, selection) { 0f } } }, enabled = !busy)
			}
			// With several pages: each page the selection is not wholly on, its tiles going to the first free spots there.
			if (snapshot.atlas.pages.size > 1) {
				val onPages = layers.mapNotNull { it.tile?.shownAs(texture.shown)?.page }
				for (info in snapshot.atlas.pages) {
					if (onPages.isEmpty() || onPages.all { it == info.index }) continue
					CompactMenuItem(tr("texture.menu.moveToPage", info.index + 1), onClick = { run {
						if (vm.moveTextureTilesToPage(snapshot, selection, info.index)) vm.setTexturePage(info.index)
					} }, enabled = !busy)
				}
			}
			val locked = layers.count { it.override.lock }
			val allLocked = locked == layers.size
			CompactMenuItem(lockLabel(locked, layers.size), onClick = { run { vm.setTextureLock(snapshot, selection, !allLocked) } },
				enabled = !busy && !sessionOpen, active = allLocked,
				icon = { IconLock(locked = locked > 0, tint = if (locked > 0) colors.accent else colors.textMuted) })
			CompactMenuDivider()
			CompactMenuItem(tr("texture.menu.arrangeSelection"), onClick = { run { vm.arrangeAtlas(snapshot, selection, onlySelection = true) } },
				enabled = !busy && !sessionOpen)
			if (single != null) {
				CompactMenuItem(tr("texture.inspector.replace"), onClick = { run {
					NativeFilePicker.chooseTransparentImages().firstOrNull()?.let { vm.replaceLayerImage(snapshot, single.layerId, it) }
				} }, enabled = !busy && !sessionOpen)
			}
			CompactMenuItem(
				text = tr("enhance.menu.selectedLayers", selection.size),
				onClick = { run { vm.openTextureEnhance(io.github.psd2live.application.assetbridge.EnhanceScope.Layers(selection.toSet())) } },
				enabled = !busy && !sessionOpen,
			)
			CompactMenuItem(tr("texture.menu.frame"), onClick = { run(onFrame) }, trailingText = frameKey)
		} else {
			val page = texture.selectedPage.coerceIn(0, snapshot.atlas.pages.lastIndex)
			CompactMenuSection(tr("texture.menu.page"))
			CompactMenuItem(tr("texture.menu.arrangeAll"), onClick = { run { vm.arrangeAtlas(snapshot, onlySelection = false) } },
				enabled = !busy && !sessionOpen)
			CompactMenuItem(tr("texture.menu.savePage"), onClick = { run {
				NativeFilePicker.chooseSavePngFile(title = tr("texture.menu.savePage"), defaultName = "atlas_page${page + 1}.png")
					?.let { vm.saveAtlasPage(snapshot, page, java.io.File(it)) }
			} })
			CompactMenuDivider()
			CompactMenuItem(tr("texture.menu.selectAll"), onClick = { run { vm.selectLayers(snapshot.tiles(page).map { it.layerId }) } },
				trailingText = state.keymap.labelFor(ShortcutAction.SELECT_ALL))
			CompactMenuItem(tr("texture.menu.fitPage"), onClick = { run(onReset) }, trailingText = resetKey)
		}
	}
}

/** A zero-width stroke: one device pixel at any scale. */
private val HAIRLINE = Stroke(0f)

/** A checkerboard behind the page, so transparent texels read as empty; cells keep to the view's grid. */
private fun DrawScope.drawChecker(rect: Rect, light: Color, dark: Color) {
	val left = max(rect.left, 0f); val top = max(rect.top, 0f)
	val right = min(rect.right, size.width); val bottom = min(rect.bottom, size.height)
	if (right <= left || bottom <= top) return
	// One draw: a two-by-two cell tile repeated from the view's origin, instead of a rectangle per cell.
	drawRect(checkerBrush(Math.round(8.dp.toPx()).coerceAtLeast(1), light, dark), Offset(left, top), Size(right - left, bottom - top))
}

private var checkerCache: Pair<Triple<Int, Color, Color>, androidx.compose.ui.graphics.ShaderBrush>? = null

/** The checkerboard of [cell]-pixel squares as a repeating brush, kept while the cell and colours stay the same. */
private fun checkerBrush(cell: Int, light: Color, dark: Color): androidx.compose.ui.graphics.ShaderBrush {
	val key = Triple(cell, light, dark)
	checkerCache?.takeIf { it.first == key }?.let { return it.second }
	val image = ImageBitmap(cell * 2, cell * 2)
	androidx.compose.ui.graphics.Canvas(image).apply {
		val paint = androidx.compose.ui.graphics.Paint()
		paint.color = dark; drawRect(0f, 0f, cell * 2f, cell * 2f, paint)
		paint.color = light; drawRect(cell.toFloat(), 0f, cell * 2f, cell.toFloat(), paint); drawRect(0f, cell.toFloat(), cell.toFloat(), cell * 2f, paint)
	}
	val brush = androidx.compose.ui.graphics.ShaderBrush(androidx.compose.ui.graphics.ImageShader(image,
		androidx.compose.ui.graphics.TileMode.Repeated, androidx.compose.ui.graphics.TileMode.Repeated))
	checkerCache = key to brush
	return brush
}

/**
 * Each tile's meshes on [page] as one wireframe per layer: the preview model's triangles at their texture
 * coordinates, when that model's atlas is this version's. Built off the UI thread, once per model and page; null
 * until they are, or while the model is another version's.
 */
@Composable
private fun rememberMeshes(state: PSD2LiveState, snapshot: TextureSnapshot, page: Int): AtlasMeshes? {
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
				fun x(v: Int) = uv[v * 2] * pageEntry.width
				fun y(v: Int) = uv[v * 2 + 1] * pageEntry.height
				// Each edge once: neighbouring triangles share theirs, and a wireframe is mostly shared edges.
				val edges = io.github.psd2live.render.MeshWireframe.uniqueEdges(mesh.indices)
				for (e in edges.indices step 2) {
					val a = edges[e]; val b = edges[e + 1]
					if (a * 2 + 1 >= uv.size || b * 2 + 1 >= uv.size) continue
					path.moveTo(x(a), y(a)); path.lineTo(x(b), y(b))
					lines += x(a); lines += -y(a); lines += x(b); lines += -y(b)
				}
			}
			AtlasMeshes(paths, segments.mapValues { it.value.toFloatArray() })
		}
	}
	return built?.takeIf { it.first == Triple(model, snapshot, page) }?.second
}

/**
 * Lazily decodes only the currently viewed page's raw PNG when the page has no arranged tiles (such as an
 * un-repacked imported CMO3) so the canvas displays its imported pixels instead of an empty checkerboard.
 */
@Composable
private fun rememberRawPageRaster(snapshot: TextureSnapshot, page: Int, enabled: Boolean): io.github.psd2live.document.art.LayerRaster? {
	val value by produceState<io.github.psd2live.document.art.LayerRaster?>(null, snapshot, page, enabled) {
		value = if (!enabled) null else withContext(Dispatchers.Default) {
			runCatching {
				val decoded = io.github.psd2live.codec.image.PngCodec.read(snapshot.pagePng(page))
				io.github.psd2live.document.art.LayerRaster(decoded.width, decoded.height, decoded.rgba)
			}.getOrNull()
		}
	}
	return value
}

/**
 * Each tile's raster as a Compose image, made off the UI thread. Images are kept by raster identity, so a commit
 * converts only the rasters it changed; empty while the GPU draws the page from the rasters themselves.
 */
@Composable
private fun rememberTileImages(snapshot: TextureSnapshot, enabled: Boolean): Map<String, ImageBitmap> {
	val value by produceState(emptyMap<String, ImageBitmap>(), snapshot, enabled) {
		value = if (!enabled) emptyMap() else withContext(Dispatchers.Default) {
			snapshot.atlas.tiles.mapNotNull { tile ->
				val raster = snapshot.tileRaster(tile.layerId) ?: return@mapNotNull null
				tile.layerId to synchronized(tileImageCache) {
					tileImageCache.getOrPut(raster.rgba) { rgbaImageBitmap(raster.width, raster.height, raster.rgba) }
				}
			}.toMap()
		}
	}
	return value
}

private val tileImageCache = java.util.WeakHashMap<ByteArray, ImageBitmap>()

/** The cells of a tile arranged by its meshes, in page pixels: the only part of its rectangle it shows. */
private fun maskPath(shape: io.github.psd2live.core.AtlasArrange.Shape): Path = Path().apply {
	val cell = io.github.psd2live.core.AtlasArrange.CELL.toFloat()
	for (r in 0 until shape.height) {
		val run = shape.runs[r]
		for (k in run.indices step 2) addRect(Rect((shape.column + run[k]) * cell, (shape.row + r) * cell,
			(shape.column + run[k + 1]) * cell, (shape.row + r + 1) * cell))
	}
}
