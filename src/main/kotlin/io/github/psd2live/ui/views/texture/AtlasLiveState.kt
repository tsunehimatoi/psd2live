/**
 * High-frequency interactive camera, hover, and drag state for the atlas viewport kept off Compose recomposition.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.unit.IntSize
import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.ui.BoundingBox
import io.github.psd2live.ui.BoundingHandle
import io.github.psd2live.ui.TransformFrame
import io.github.psd2live.ui.rotateAbout
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.TileDragDraft
import kotlin.math.min

internal const val ATLAS_PAGE_MARGIN = 24f

/**
 * Where the atlas page last showed, for the development tools that drive the real window: the view's top left in
 * window pixels and its camera (left, top, scale). Written on the UI thread, read by the tools.
 */
internal object AtlasPageProbe {
	@Volatile var origin: Offset = Offset.Zero
	@Volatile var camera: FloatArray = floatArrayOf(0f, 0f, 1f)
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

/**
 * High-frequency interactive camera, hover and drag state for [AtlasPageView], kept off Compose snapshot state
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
	@Volatile var anchorDrag: String? = null
	@Volatile var anchors: Map<String, Offset> = emptyMap()
	@Volatile var tileDrag: TileDragDraft? = null
	@Volatile var space: Boolean = false
	@Volatile var panFrom: Offset? = null
	@Volatile var panButton: PointerButton? = null
	@Volatile var zoomDrag: Pair<Offset, Float>? = null
	@Volatile var pointer: Offset? = null
	@Volatile var version: Long = 0L
		private set

	var lastClick: Pair<String, Long>? = null
	var boundPage: Int = -1
	var boundSnapshot: TextureSnapshot? = null
	val overlayCache = AtlasOverlaySceneCache()
	val scratchOutline = Path()

	val fallbackTick = mutableStateOf(0L)
	val cursorState = mutableStateOf(java.awt.Cursor.getDefaultCursor())
	/** Window-space bounds of page thumbnail cards in [AtlasPageStrip] for cross-page tile drop hit-testing. */
	val pageStripTargets = HashMap<Int, Rect>()
	/** Page index currently highlighted as a cross-page drop target during tile drag. */
	val dragDropPage = mutableStateOf<Int?>(null)

	fun pageTargetAt(windowPos: Offset): Int? =
		pageStripTargets.entries.firstOrNull { windowPos in it.value }?.key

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

	fun syncPageAndSnapshot(page: Int, snapshot: TextureSnapshot, gpu: WindowGpu?) {
		if (boundPage != page) {
			boundPage = page
			boundSnapshot = snapshot
			zoom = 1f
			pan = Offset.Zero
			hovered = null
			notifyChange(gpu)
		} else if (boundSnapshot !== snapshot) {
			boundSnapshot = snapshot
			if (hovered != null) {
				hovered = null
				notifyChange(gpu)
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
		if (!hasActiveGesture() && dragDropPage.value == null) return
		tileDrag = null
		densityDrag = null
		turnDrag = null
		anchorDrag = null
		marquee = null
		dragDropPage.value = null
		notifyChange(gpu)
	}
}

/** Page-to-view mapping: a texture pixel (x, y) shows at (left + x * scale, top + y * scale). */
internal data class PageTransform(val left: Float, val top: Float, val scale: Float) {
	fun toView(x: Float, y: Float) = Offset(left + x * scale, top + y * scale)
	fun toPage(point: Offset) = Offset((point.x - left) / scale, (point.y - top) / scale)
	fun rect(x: Float, y: Float, width: Float, height: Float) = Rect(toView(x, y), Size(width * scale, height * scale))
}

internal data class DensityDrag(
	val layerIds: List<String>,
	val primary: String,
	val anchor: Offset,
	val handle: BoundingHandle,
	val factor: Float,
	val collides: Boolean = false,
)

internal data class TurnDrag(
	val layerId: String,
	val rotation: Float,
	val x: Int,
	val y: Int,
	val width: Int,
	val height: Int,
	val collides: Boolean = false,
)

internal data class AtlasMenu(val at: Offset, val layerId: String?)

internal fun scaledTile(tile: WorkspaceAtlasTile, drag: DensityDrag): WorkspaceAtlasTile {
	val width = Math.round(tile.width * drag.factor).coerceAtLeast(1)
	val height = Math.round(tile.height * drag.factor).coerceAtLeast(1)
	val nextScaleX = tile.scaleX * drag.factor
	val nextScaleY = tile.scaleY * drag.factor
	val nextRotOffX = tile.rotatedOffsetX * drag.factor
	val nextRotOffY = tile.rotatedOffsetY * drag.factor
	if (tile.layerId != drag.primary) {
		return tile.copy(
			width = width,
			height = height,
			scaleX = nextScaleX,
			scaleY = nextScaleY,
			rotatedOffsetX = nextRotOffX,
			rotatedOffsetY = nextRotOffY,
		)
	}
	val frame = TileFrame.of(tile)
	val fixed = frame.toPage(drag.anchor.x, drag.anchor.y)
	val newContentW = frame.contentWidth * drag.factor
	val newContentH = frame.contentHeight * drag.factor
	val corner = Offset(drag.anchor.x * drag.factor, drag.anchor.y * drag.factor)
	val r = Math.toRadians(frame.rotation.toDouble())
	val c = kotlin.math.cos(r).toFloat()
	val s = kotlin.math.sin(r).toFloat()
	val dx = corner.x - newContentW / 2f
	val dy = corner.y - newContentH / 2f
	val cx = fixed[0] - (c * dx - s * dy)
	val cy = fixed[1] - (s * dx + c * dy)
	return tile.copy(
		x = Math.round(cx + nextRotOffX - width / 2f),
		y = Math.round(cy + nextRotOffY - height / 2f),
		width = width,
		height = height,
		scaleX = nextScaleX,
		scaleY = nextScaleY,
		rotatedOffsetX = nextRotOffX,
		rotatedOffsetY = nextRotOffY,
	)
}

internal fun boxOf(frame: TileFrame, transform: PageTransform, anchor: Offset?): TransformFrame {
	val c = transform.toView(frame.centre.x, frame.centre.y)
	val hw = frame.contentWidth * transform.scale / 2f
	val hh = frame.contentHeight * transform.scale / 2f
	return TransformFrame(BoundingBox(c.x - hw, c.y - hh, c.x + hw, c.y + hh), c, frame.rotation).withAnchor(anchor)
}

internal fun cornerPoints(handle: BoundingHandle, width: Float, height: Float): Pair<Offset, Offset> = when (handle) {
	BoundingHandle.TOP_LEFT -> Offset(0f, 0f) to Offset(width, height)
	BoundingHandle.TOP_RIGHT -> Offset(width, 0f) to Offset(0f, height)
	BoundingHandle.BOTTOM_LEFT -> Offset(0f, height) to Offset(width, 0f)
	else -> Offset(width, height) to Offset(0f, 0f)
}

internal fun turnedTile(tile: WorkspaceAtlasTile, anchor: Offset, rotation: Float): WorkspaceAtlasTile {
	val frame = TileFrame.of(tile)
	val centre = frame.centre.rotateAbout(anchor, rotation - frame.rotation)
	val (newW, newH) = tile.rotatedAabbSize(rotation)
	return tile.copy(
		x = Math.round(centre.x - newW / 2f),
		y = Math.round(centre.y - newH / 2f),
		width = newW,
		height = newH,
		rotation = rotation,
		rotatedOffsetX = 0f,
		rotatedOffsetY = 0f,
	)
}
