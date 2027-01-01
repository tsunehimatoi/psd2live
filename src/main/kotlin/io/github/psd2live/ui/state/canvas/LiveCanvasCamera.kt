/**
 * Non-snapshot live camera, pointer-drag, and FPS channel for high-frequency canvas viewport updates.
 */
package io.github.psd2live.ui.state

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.unit.IntSize
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.CubismViewport
import io.github.psd2live.render.WindowGpu
import kotlinx.coroutines.channels.Channel

/**
 * Non-snapshot live camera and pointer-drag channel for a single canvas viewport.
 *
 * Pan, zoom, drag coordinates, and live Preview FPS mutate only plain `@Volatile` fields and monotonic version
 * counters so `WindowCompositor.composeNeedsRender()` remains `false` during high-frequency pointer moves (zero
 * Compose recomposition and zero full-window `PictureRecorder` replay). When compositing is inactive (software or
 * headless rendering), [observeFallback] / [observeFpsFallback] bump a Compose tick so fallback rendering keeps
 * identical per-frame updates.
 */
internal class LiveCanvasCamera(
	initialZoom: Double = 1.0,
	initialPanX: Double = 0.0,
	initialPanY: Double = 0.0,
) {
	@Volatile var zoom: Double = initialZoom
		private set
	@Volatile var panX: Double = initialPanX
		private set
	@Volatile var panY: Double = initialPanY
		private set
	@Volatile var isDragging: Boolean = false
		private set
	@Volatile var version: Long = 0L
		private set

	@Volatile var liveFps: Float = 0f
		private set
	@Volatile var fpsVersion: Long = 0L
		private set
	private val _fpsFlow = kotlinx.coroutines.flow.MutableStateFlow(0f)

	/** Plain non-snapshot pointer session state — never read during Compose composition or draw. */
	var lastDragPos: Offset = Offset.Zero
	var dragStartPos: Offset = Offset.Zero
	var zoomDragAnchor: Offset? = null
	var cameraDirty: Boolean = false
	var brushAdjustButton: PointerButton? = null
	var temporarySelectButton: PointerButton? = null

	/** Signals the debounced wheel-settle persistence coroutine without restarting a `LaunchedEffect`. */
	val persistSignal = Channel<Unit>(Channel.CONFLATED)

	/** Signals a paused Preview frame pump that the camera moved and a new native frame is needed. */
	val cameraActivity = Channel<Unit>(Channel.CONFLATED)

	private val fallbackTickState = mutableIntStateOf(0)
	private val fpsFallbackTickState = mutableIntStateOf(0)

	/** Read inside non-composited draw fallback so software/headless canvases redraw on live camera changes. */
	fun observeFallback(): Int = fallbackTickState.intValue

	/** Read inside non-composited Preview stats pill fallback so software/headless builds update FPS/zoom text. */
	fun observeFpsFallback(): Int = fpsFallbackTickState.intValue

	/** Wakes paused/settled Preview frame pumps on viewport resize without restarting their coroutine. */
	fun notifyViewportSizeChanged() {
		version++
		cameraActivity.trySend(Unit)
	}

	/**
	 * Applies document camera state when no local drag or unsettled wheel zoom owns the camera.
	 * Returns true if the camera changed.
	 */
	fun syncFromDocument(
		docZoom: Float,
		docPanX: Float,
		docPanY: Float,
		gpu: WindowGpu?,
		compositedActive: Boolean,
	): Boolean {
		if (isDragging || cameraDirty) return false
		val nextZoom = docZoom.toDouble()
		val nextPanX = docPanX.toDouble()
		val nextPanY = docPanY.toDouble()
		if (zoom == nextZoom && panX == nextPanX && panY == nextPanY) return false
		zoom = nextZoom
		panX = nextPanX
		panY = nextPanY
		version++
		cameraActivity.trySend(Unit)
		notifyRedraw(gpu, compositedActive)
		return true
	}

	/** Translates pan by ([dx], [dy]) screen pixels in real time without touching Compose snapshot state. */
	fun panBy(
		dx: Double,
		dy: Double,
		gpu: WindowGpu?,
		compositedActive: Boolean,
	): Boolean {
		if (dx == 0.0 && dy == 0.0) return false
		panX += dx
		panY += dy
		cameraDirty = true
		version++
		cameraActivity.trySend(Unit)
		notifyRedraw(gpu, compositedActive)
		return true
	}

	/** Sets camera coordinates directly (zoom-at-cursor, reset, frame selection). */
	fun setCamera(
		nextZoom: Double,
		nextPanX: Double,
		nextPanY: Double,
		dirty: Boolean,
		gpu: WindowGpu?,
		compositedActive: Boolean,
	): Boolean {
		val changed = zoom != nextZoom || panX != nextPanX || panY != nextPanY
		val dirtyChanged = cameraDirty != dirty
		if (!changed && !dirtyChanged) return false
		zoom = nextZoom
		panX = nextPanX
		panY = nextPanY
		cameraDirty = dirty
		if (changed) {
			version++
			cameraActivity.trySend(Unit)
			notifyRedraw(gpu, compositedActive)
		}
		if (dirty && !isDragging) {
			persistSignal.trySend(Unit)
		}
		return changed
	}

	fun beginDrag(
		pos: Offset,
		zoomAnchor: Offset?,
		gpu: WindowGpu?,
		compositedActive: Boolean,
	) {
		isDragging = true
		zoomDragAnchor = zoomAnchor
		lastDragPos = pos
		dragStartPos = pos
		version++
		notifyRedraw(gpu, compositedActive)
	}

	/** Ends an active pan/zoom drag. Returns true if a drag was active. */
	fun endDrag(gpu: WindowGpu?, compositedActive: Boolean): Boolean {
		val wasDragging = isDragging
		zoomDragAnchor = null
		if (!wasDragging) return false
		isDragging = false
		version++
		notifyRedraw(gpu, compositedActive)
		return true
	}

	fun markClean() {
		cameraDirty = false
	}

	fun setFps(nextFps: Float, gpu: WindowGpu?, compositedActive: Boolean = true) {
		if (liveFps == nextFps) return
		liveFps = nextFps
		_fpsFlow.value = nextFps
		fpsVersion++
		if (compositedActive && gpu != null && gpu.composited.value) {
			gpu.requestRedraw()
		} else {
			fpsFallbackTickState.intValue++
		}
	}

	fun tabCamera(): TabCamera = TabCamera(zoom.toFloat(), panX.toFloat(), panY.toFloat())

	fun viewport(model: RigPreviewModel, size: IntSize, margin: Int = 34): CanvasViewport {
		val width = model.analysis.source.widthPx.toFloat().coerceAtLeast(1f)
		val height = model.analysis.source.heightPx.toFloat().coerceAtLeast(1f)
		val fit = minOf(
			(size.width - margin * 2).coerceAtLeast(1) / width.toDouble(),
			(size.height - margin * 2).coerceAtLeast(1) / height.toDouble(),
		)
		val scale = fit * zoom
		return CanvasViewport(
			scale,
			(size.width - width * scale) * 0.5 + panX,
			(size.height - height * scale) * 0.5 + panY,
			width,
			height,
		)
	}

	fun cubismViewport(model: RigPreviewModel, width: Int, height: Int): CubismViewport {
		val safeWidth = width.coerceAtLeast(1).toDouble()
		val safeHeight = height.coerceAtLeast(1).toDouble()
		val edit = viewport(model, IntSize(width.coerceAtLeast(1), height.coerceAtLeast(1)))
		return CubismViewport(
			(edit.canvasHeight * edit.scale / minOf(safeWidth, safeHeight)).toFloat(),
			(panX / (safeWidth * 0.5)).toFloat(),
			(-panY / (safeHeight * 0.5)).toFloat(),
		)
	}

	private fun notifyRedraw(gpu: WindowGpu?, compositedActive: Boolean) {
		if (compositedActive && gpu != null && gpu.composited.value) {
			gpu.requestRedraw()
		} else {
			fallbackTickState.intValue++
		}
	}
}
