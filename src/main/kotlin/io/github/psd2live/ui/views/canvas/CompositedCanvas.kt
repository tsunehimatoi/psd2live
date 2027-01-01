/** Compose canvas wrapper backed by a window compositor Picture layer for decoupled redraws. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.psd2live.render.CompositedView
import io.github.psd2live.render.DeadContextRetainer
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.util.closeQuietly
import org.jetbrains.skia.Picture
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A canvas the window compositor draws ([CompositedView]) while [enabled] and the window composites: its Compose
 * draw only clears a hole ([clear]) and leaves [onDraw] to the compositor, which records it once into a picture and
 * draws that picture under the window's cached Compose picture every frame. The snapshot state [onDraw] reads is
 * observed here, so a change asks the window for a frame and records again without invalidating Compose's scene:
 * a pose, a hover or a dragged point no longer replays the whole window. Otherwise it draws as a [androidx.compose.foundation.Canvas].
 *
 * Views of one place paint from the lowest [order] up. A canvas over another composited one passes [clear] false: the
 * one under it cleared the hole already, and clearing again would erase whatever Compose drew between them. Canvases of
 * one [layer] paint together into one multisampled texture ([CompositedView.layer]), so the one over blends with the
 * one under it as it did in Compose.
 */
@Composable
internal fun CompositedCanvas(
	modifier: Modifier,
	gpu: WindowGpu?,
	viewId: String,
	enabled: Boolean,
	origin: State<Offset>,
	order: Int = 0,
	clear: Boolean = true,
	layer: String? = null,
	liveVersion: (() -> Long)? = null,
	onDraw: DrawScope.() -> Unit,
) {
	val draw = rememberUpdatedState(onDraw)
	val on = rememberUpdatedState(enabled)
	val version = rememberUpdatedState(liveVersion)
	val view = remember(gpu, viewId, order, clear, layer) { CompositedDraw(gpu, viewId, order, clear, layer, draw, on, origin, version) }
	DisposableEffect(view) {
		view.start()
		onDispose { view.dispose() }
	}
	// The draw lambda is the remembered view's: a recomposition hands the modifier the same one, so Compose does
	// not draw (and the compositor replay) the window again just because this canvas composed.
	Spacer(
		modifier
			.onGloballyPositioned(view.onPositioned)
			.onLayoutRectChanged(throttleMillis = 0, debounceMillis = 0, callback = view.onRectChanged)
			.drawBehind(view.composeDraw),
	)
}

internal class CompositedDraw(
	private val gpu: WindowGpu?,
	private val viewId: String,
	private val order: Int,
	private val clear: Boolean,
	private val layer: String?,
	private val draw: State<DrawScope.() -> Unit>,
	private val enabled: State<Boolean>,
	private val origin: State<Offset>,
	private val liveVersion: State<(() -> Long)?>,
) {
	private val stale = AtomicBoolean(true)
	private var lastLiveVersion = Long.MIN_VALUE
	private val recorder = PictureRecorder()
	private val drawScope = CanvasDrawScope()
	private val observer = SnapshotStateObserver { change ->
		if (javax.swing.SwingUtilities.isEventDispatchThread()) change() else javax.swing.SwingUtilities.invokeLater(change)
	}
	private val onChanged: (Any) -> Unit = {
		stale.set(true)
		gpu?.requestRedraw()
	}
	private var shown = false
	private var disposed = false
	private var picture: Picture? = null
	private var cachedView: CompositedView? = null
	private var lastCoords: androidx.compose.ui.layout.LayoutCoordinates? = null
	private var lastLeft = Float.NaN
	private var lastTop = Float.NaN
	private var lastWidth = -1f
	private var lastHeight = -1f
	private var lastDensity = -1f
	private var lastFontScale = -1f
	private var lastDirection: LayoutDirection? = null
	private var unregisterGpuHolder: (() -> Unit)? = null

	val onPositioned: (androidx.compose.ui.layout.LayoutCoordinates) -> Unit = { coords ->
		lastCoords = coords
		if (coords.isAttached) syncPositionIfMoved(coords.positionInWindow())
	}

	val onRectChanged: (androidx.compose.ui.spatial.RelativeLayoutBounds) -> Unit = { bounds ->
		val pos = lastCoords?.takeIf { it.isAttached }?.positionInWindow()
			?: bounds.positionInWindow.let { Offset(it.x.toFloat(), it.y.toFloat()) }
		syncPositionIfMoved(pos)
	}

	private fun syncPositionIfMoved(pos: Offset) {
		val windowGpu = gpu ?: return
		if (!shown || disposed || !enabled.value || !windowGpu.composited.value) return
		val prev = cachedView ?: return
		if (lastWidth <= 0f || lastHeight <= 0f || lastDensity <= 0f) return
		val dir = lastDirection ?: return
		if (kotlin.math.abs(pos.x - lastLeft) <= 0.05f && kotlin.math.abs(pos.y - lastTop) <= 0.05f) return
		lastLeft = pos.x
		lastTop = pos.y
		val drawDensity = Density(lastDensity, lastFontScale)
		val holeSize = Size(lastWidth, lastHeight)
		val next = CompositedView(
			left = pos.x,
			top = pos.y,
			width = prev.width,
			height = prev.height,
			order = order,
			layer = layer,
			stale = { isStale() },
			prepare = { prepare(drawDensity, dir, holeSize) },
			isEmpty = { picture?.approximateOpCount == 0 },
		) { target, _ ->
			paint(target, drawDensity, dir, holeSize)
		}
		cachedView = next
		windowGpu.showView(viewId, next)
		windowGpu.requestRedraw()
	}

	fun start() {
		observer.start()
		if (unregisterGpuHolder == null) {
			unregisterGpuHolder = gpu?.registerPictureHolder(::releasePicture)
		}
	}

	/**
	 * Drops [picture] when the owning [WindowGpu] tears down. Closes it immediately when the GL context is still
	 * alive and current, or retains it in [DeadContextRetainer] when the context is already destroyed so neither
	 * EDT nor Skiko's `Reference Cleaner` GC thread can finalize adopted GPU `SkImage` refs against a dead `HGLRC`.
	 */
	internal fun releasePicture(releaseGpuResources: Boolean) {
		val current = picture ?: return
		picture = null
		stale.set(true)
		if (releaseGpuResources) {
			current.closeQuietly()
		} else {
			DeadContextRetainer.retain(current)
		}
	}

	fun dispose() {
		if (disposed) return
		disposed = true
		val wasShown = shown
		unregisterGpuHolder?.invoke()
		unregisterGpuHolder = null
		observer.stop()
		observer.clear()
		hide()
		if (wasShown) gpu?.requestRedraw()
		val current = picture
		picture = null
		if (current != null) {
			val windowGpu = gpu
			if (windowGpu != null) windowGpu.releaseGpuManaged(current) else current.closeQuietly()
		}
		recorder.closeQuietly()
	}

	private fun hide() {
		if (shown) {
			val current = cachedView
			if (current != null) gpu?.hideView(viewId, current) else gpu?.hideView(viewId)
		}
		shown = false
		cachedView = null
		lastLeft = Float.NaN
		lastTop = Float.NaN
		lastWidth = -1f
		lastHeight = -1f
	}

	val composeDraw: DrawScope.() -> Unit = {
		val gpu = gpu
		if (gpu != null && enabled.value && gpu.composited.value && gpu.compositing) {
			val at = lastCoords?.takeIf { it.isAttached }?.positionInWindow() ?: origin.value
			val d = density
			val fs = fontScale
			val drawDensity = Density(d, fs)
			val direction = layoutDirection
			val holeSize = size
			val wasShown = shown
			shown = true
			val recordFormatChanged = !wasShown ||
				holeSize.width != lastWidth ||
				holeSize.height != lastHeight ||
				d != lastDensity ||
				fs != lastFontScale ||
				direction != lastDirection
			val viewBoundsChanged = cachedView == null ||
				recordFormatChanged ||
				at.x != lastLeft ||
				at.y != lastTop
			val view = if (viewBoundsChanged) {
				lastLeft = at.x
				lastTop = at.y
				lastWidth = holeSize.width
				lastHeight = holeSize.height
				lastDensity = d
				lastFontScale = fs
				lastDirection = direction
				CompositedView(
					left = at.x,
					top = at.y,
					width = holeSize.width,
					height = holeSize.height,
					order = order,
					layer = layer,
					stale = { isStale() },
					prepare = { prepare(drawDensity, direction, holeSize) },
					isEmpty = { picture?.approximateOpCount == 0 },
				) { target, _ ->
					paint(target, drawDensity, direction, holeSize)
				}.also { cachedView = it }
			} else {
				cachedView!!
			}
			gpu.showView(viewId, view)
			// Only invalidate the recorded picture when size, density, or layout direction actually changed,
			// keeping unchanged edit-canvas MSAA overlay layers cached while unrelated panels scroll.
			if (recordFormatChanged) stale.set(true)
			if (clear) drawRect(Color.Transparent, blendMode = BlendMode.Clear)
		} else {
			hide()
			draw.value(this)
		}
	}

	internal fun isStale(): Boolean =
		stale.get() || picture == null || liveVersion.value?.let { it() != lastLiveVersion } == true

	internal fun prepare(density: Density, direction: LayoutDirection, size: Size): Boolean {
		if (disposed || gpu?.valid() == false || size.width <= 0f || size.height <= 0f) return false
		val versionProvider = liveVersion.value
		val currentVersion = versionProvider?.invoke() ?: Long.MIN_VALUE
		if (!stale.getAndSet(false) && picture != null && (versionProvider == null || currentVersion == lastLiveVersion)) {
			return false
		}
		val recording = recorder.beginRecording(Rect.makeWH(size.width, size.height))
		var succeeded = false
		try {
			observer.observeReads(this, onChanged) {
				drawScope.draw(density, direction, recording.asComposeCanvas(), size) { draw.value(this) }
			}
			succeeded = true
		} finally {
			val finished = recorder.finishRecordingAsPicture()
			if (succeeded) {
				lastLiveVersion = currentVersion
				picture?.close()
				picture = finished
			} else {
				finished.close()
				stale.set(true)
			}
		}
		return succeeded
	}

	internal fun paint(target: org.jetbrains.skia.Canvas, density: Density, direction: LayoutDirection, size: Size) {
		if (disposed || gpu?.valid() == false || size.width <= 0f || size.height <= 0f) return
		prepare(density, direction, size)
		val recorded = picture ?: return
		if (recorded.approximateOpCount > 0) target.drawPicture(recorded)
	}
}
