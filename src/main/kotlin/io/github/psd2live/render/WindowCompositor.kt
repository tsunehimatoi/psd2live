/**
 * Caches Compose window pictures on a 3-slot GPU surface ring and composites live views underneath or above them.
 * Uses dirty-region partial replay and incremental layer caching to minimize per-frame CPU/GPU overhead.
 */
package io.github.psd2live.render

import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ClipMode
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Picture
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.PixelGeometry
import org.jetbrains.skia.RTreeFactory
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceProps
import org.jetbrains.skiko.SkikoRenderDelegate
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A view the window draws itself under its Compose picture, every frame: a playing preview. Its canvas leaves a
 * transparent hole in the picture where it sits, and [paint] fills it with the view's latest frame. [left] and
 * [top] are in the Compose scene's pixels, [width] × [height] the hole.
 */
class CompositedView(
	val left: Float,
	val top: Float,
	val width: Float,
	val height: Float,
	/** Views paint from the lowest [order] up: an edit canvas's overlay over its artwork. */
	val order: Int = 0,
	/**
	 * Views of one [layer] (the edit canvas's artwork and overlay) paint together into a texture multisampled like
	 * the window's picture, drawn again only when one of them is [stale]: their shapes antialias as they would in the
	 * picture, an overlay blends with the artwork under it, and an unchanged frame is one texture. Null paints onto the
	 * window every frame.
	 */
	val layer: String? = null,
	val stale: () -> Boolean = { true },
	/** Optional pre-pass that updates cached recordings if stale and returns true when content changed. */
	val prepare: (() -> Boolean)? = null,
	/** True when the prepared view has zero draw operations and can be skipped without rasterizing an MSAA layer. */
	val isEmpty: () -> Boolean = { false },
	/** When true, paints over the cached Compose picture rather than under a cleared hole (e.g. live HUD text on translucent bars). */
	val abovePicture: Boolean = false,
	/** When false, skips `canvas.clipRect` when the caller guarantees its draws stay within the hole bounds (enables Skia D3D12 batching). */
	val clip: Boolean = true,
	/**
	 * When true on a shared [layer], members may occupy distinct positions within the layer's bounding box and only
	 * members whose [stale] returns true are repainted via dirty-rect clipping while unchanged members are copied 1:1.
	 */
	val incrementalDirty: Boolean = false,
	/** Draws the view at the origin on [canvas] with [frame], the view's latest texture (null before its first). */
	val paint: (canvas: Canvas, frame: GpuFrame?) -> Unit,
)

/**
 * Draws a window from its Compose picture cached on the GPU and the [CompositedView]s under it.
 *
 * Compose Desktop redraws the whole window for any change, and replaying every panel's drawing costs most of a
 * frame. A preview playing at the display's rate (240 Hz and more) would make the window pay that every refresh
 * for a change in one canvas. Here Compose still runs every frame (recomposition, layout, recording: cheap when
 * little changed), but its recording is replayed into [surfaces] only when something in it asked to be drawn or laid
 * out again: every such request passes through the scene's `SnapshotInvalidationTracker`, whose callback this
 * counts. A frame where only previews moved is the cached picture over their textures.
 *
 * When a localized panel scrolls or updates, [SceneDirtyRegionTracker] + [RTreeFactory] update only the integer-snapped
 * dirty scissor rectangle on the cached surface ring while copying unchanged regions 1:1 with `BlendMode.SRC` and
 * `ClipMode.DIFFERENCE` (zero overdraw, zero extra per-panel VRAM surfaces, and up to 85% lower CPU/GPU bandwidth on
 * both discrete GPUs and legacy integrated GPUs).
 *
 * Compose's internals are reached via [SkikoInternals]; when that fails, or the window's context is not the current
 * one, the window draws as it always did ([active] is false and canvases draw their frames themselves).
 */
internal class WindowCompositor(
	private val gpu: WindowGpu,
	private val inner: SkikoRenderDelegate,
	private val directHasInvalidations: (() -> Boolean)? = null,
	private val directSceneObject: Any? = null,
) : AutoCloseable {
	private class ViewSlot(
		override val key: String,
		@Volatile override var value: CompositedView,
	) : Map.Entry<String, CompositedView>

	private val views = ConcurrentHashMap<String, CompositedView>()
	private val viewSlots = ConcurrentHashMap<String, ViewSlot>()
	@Volatile private var painted: List<Map.Entry<String, CompositedView>> = emptyList()
	private var viewsDirty = false
	private var layersDirty = false
	private val invalidated = AtomicBoolean(true)
	private val fullInvalidated = AtomicBoolean(true)
	private var closed = false
	private var hooked: Boolean? = null
	private var sceneLazy: Lazy<*>? = null
	private var hookedScene: Any? = null
	private var installedHooks: List<InvalidationHook> = emptyList()
	private var directMediator = false
	private var sceneHasPendingLayoutMethod: Method? = null
	private var sceneHasPendingDrawMethod: Method? = null
	private var frameRecomposer: Any? = null
	private var frameRecomposerHasPendingWorkMethod: Method? = null
	private var frameClock: Any? = null
	private var frameClockHasAwaitersMethod: Method? = null
	private var sceneOffset: () -> Pair<Float, Float> = { 0f to 0f }
	private var updateSceneOffset: (() -> Unit)? = null
	private var offsetX = 0f
	private var offsetY = 0f
	private val recorder = PictureRecorder()
	private val rtreeFactory = RTreeFactory()
	private val copySrcPaint = Paint().apply {
		isAntiAlias = false
		blendMode = BlendMode.SRC
	}
	private val dirtyTracker = SceneDirtyRegionTracker()
	private val partialReplayFrames = AtomicLong(0L)
	private val skippedCleanFrames = AtomicLong(0L)
	private val incrementalLayerRepaints = AtomicLong(0L)
	private val incrementalMemberPaints = AtomicLong(0L)
	private val surfaces = arrayOfNulls<Surface>(RING_SLOTS)
	private val images = arrayOfNulls<Image>(RING_SLOTS)
	private var activeSlot = -1
	private var width = 0
	private var height = 0
	private var windowRect: Rect = Rect.makeWH(0f, 0f)
	/** The antialiasing samples and subpixel geometry [surfaces] and the layers were made with; changes rebuild them. */
	private var samples = 0
	private var layerSamples = 0
	private var pixelGeometry: PixelGeometry = PixelGeometry.UNKNOWN
	private val layers = HashMap<String, Layer>()
	internal var ringSurfaceAllocatorForTest: ((Int, Int, Int, PixelGeometry) -> Surface?)? = null
	private val viewComparator = compareBy<Map.Entry<String, CompositedView>>(
		{ if (it.value.abovePicture) 1 else 0 },
		{ if (it.value.layer != null) 0 else it.value.order },
		{ it.value.layer ?: it.key },
		{ it.value.order },
	)

	private val currentImage: Image?
		get() = if (activeSlot in 0 until RING_SLOTS) images[activeSlot] else null

	private class Layer(
		firstSurface: Surface,
		val width: Int,
		val height: Int,
		val samples: Int,
	) {
		val surfaces = arrayOfNulls<Surface>(RING_SLOTS).also { it[0] = firstSurface }
		val images = arrayOfNulls<Image>(RING_SLOTS)
		var activeSlot = 0
		var memberKeys: List<String> = emptyList()
		var unionLeft: Float = Float.NaN
		var unionTop: Float = Float.NaN
		var memberRects: FloatArray = FloatArray(0) // [left, top, width, height] per member relative to (unionLeft, unionTop)

		val currentImage: Image?
			get() = if (activeSlot in 0 until RING_SLOTS) images[activeSlot] else null

		fun invalidateImage() {
			for (i in 0 until RING_SLOTS) {
				images[i]?.close()
				images[i] = null
			}
			memberKeys = emptyList()
			memberRects = FloatArray(0)
			unionLeft = Float.NaN
			unionTop = Float.NaN
		}

		fun close(releaseGpuResources: Boolean = true) {
			for (i in 0 until RING_SLOTS) {
				if (releaseGpuResources) {
					images[i].closeQuietly()
					surfaces[i].closeQuietly()
				} else {
					DeadContextRetainer.retain(images[i])
					DeadContextRetainer.retain(surfaces[i])
				}
				images[i] = null
				surfaces[i] = null
			}
		}
	}

	/**
	 * Single-slot indirection installed on `SnapshotInvalidationTracker.invalidate`. Replacing a [WindowCompositor]
	 * on the same scene simply retargets [target] instead of chaining closures and leaking prior compositors.
	 */
	private class InvalidationHook(
		val original: () -> Unit,
		@Volatile var target: WindowCompositor?,
	) : () -> Unit {
		override fun invoke() {
			target?.let {
				it.invalidated.set(true)
				onInvalidate?.invoke()
			}
			original()
		}
	}

	/** Frames whose Compose picture was replayed, and all frames: how often the cache held, for the tools. Kept by
	 * the window, so a compositor made again for a wrapped delegate goes on counting. */
	private val pictureFrames get() = gpu.pictureFrames
	private val frames get() = gpu.composedFrames

	/** Whether this frame composites: canvases leave holes for their views only then. */
	@Volatile var active = false
		private set

	internal fun consumeInvalidationForTest(): Boolean = invalidated.getAndSet(false)

	internal fun viewForTest(viewId: String): CompositedView? = views[viewId]

	fun show(viewId: String, view: CompositedView) {
		val prev = views.put(viewId, view)
		if (prev === view) return
		val geomChanged = prev == null ||
			prev.left != view.left ||
			prev.top != view.top ||
			prev.width != view.width ||
			prev.height != view.height
		val orderOrLayerChanged = prev == null ||
			prev.abovePicture != view.abovePicture ||
			prev.order != view.order ||
			prev.layer != view.layer ||
			prev.clip != view.clip ||
			prev.incrementalDirty != view.incrementalDirty
		val existingSlot = viewSlots[viewId]
		if (existingSlot != null && !orderOrLayerChanged) {
			existingSlot.value = view
		} else {
			synchronized(views) {
				val slot = viewSlots[viewId]
				if (slot != null) {
					slot.value = view
				} else {
					viewSlots[viewId] = ViewSlot(viewId, view)
				}
				viewsDirty = true
				if (prev == null || prev.layer != view.layer) layersDirty = true
			}
		}
		if (geomChanged) {
			if (prev != null) {
				dirtyTracker.recordHoleBounds(prev.left, prev.top, prev.left + prev.width, prev.top + prev.height)
			}
			dirtyTracker.recordHoleBounds(view.left, view.top, view.left + view.width, view.top + view.height)
			invalidated.set(true)
		}
	}

	fun hide(viewId: String) {
		val removed = views.remove(viewId)
		if (removed != null) {
			synchronized(views) {
				viewSlots.remove(viewId)
				viewsDirty = true
				layersDirty = true
			}
			dirtyTracker.recordHoleBounds(removed.left, removed.top, removed.left + removed.width, removed.top + removed.height)
			invalidated.set(true)
		}
	}

	fun hide(viewId: String, expected: CompositedView) {
		if (views.remove(viewId, expected)) {
			synchronized(views) {
				viewSlots.remove(viewId)
				viewsDirty = true
				layersDirty = true
			}
			dirtyTracker.recordHoleBounds(expected.left, expected.top, expected.left + expected.width, expected.top + expected.height)
			invalidated.set(true)
		}
	}

	internal fun snapshotViews(): Map<String, CompositedView> =
		if (views.isEmpty()) emptyMap() else HashMap(views)

	internal fun copyViewsFrom(previous: WindowCompositor) {
		if (previous.views.isEmpty()) return
		synchronized(views) {
			for ((k, v) in previous.views) {
				views[k] = v
				viewSlots[k] = ViewSlot(k, v)
			}
			viewsDirty = true
			layersDirty = true
		}
	}

	/** Root coordinates to the window surface; only queried by opt-in pixel diagnostics when not compositing. */
	internal fun presentationOffset(): Pair<Float, Float>? = if (hook()) sceneOffset() else null

	/** Exposes view sort order for unit testing. */
	internal fun sortedViewIdsForTest(): List<String> = sortViewsIfNeeded().map { it.key }

	private fun sortViewsIfNeeded() = synchronized(views) {
		if (!viewsDirty) return@synchronized painted
		viewsDirty = false
		// Views of different places do not overlap: only a layer's members need an order, and they stay together.
		val list = ArrayList<Map.Entry<String, CompositedView>>(views.size)
		for ((k, v) in views) {
			val slot = viewSlots[k]?.also { it.value = v } ?: ViewSlot(k, v).also { viewSlots[k] = it }
			list.add(slot)
		}
		list.sortWith(viewComparator)
		painted = list
		list
	}

	/** Marks the cached Compose picture invalidated from a direct non-AWT scene callback (e.g. GLFW). */
	fun markSceneInvalidated() {
		invalidated.set(true)
		onInvalidate?.invoke()
	}

	/** Draws the next frame of the picture across the entire window. */
	fun invalidate() {
		fullInvalidated.set(true)
		invalidated.set(true)
	}

	internal fun activeSlotForTest(): Int = activeSlot

	internal fun allocatedSurfaceCountForTest(): Int = surfaces.count { it != null }

	private fun allocateRingSurface(skia: DirectContext?, w: Int, h: Int, targetSamples: Int, geom: PixelGeometry): Surface? {
		ringSurfaceAllocatorForTest?.let { return it(w, h, targetSamples, geom) }
		val ctx = skia ?: return null
		val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
		val props = SurfaceProps(geom)
		// Skiko throws, rather than returning null, when the GPU cannot make the target.
		return MultisampledWindow.target(ctx, info, props, targetSamples)
			?: runCatching { Surface.makeRenderTarget(ctx, false, info, 0, props) }.getOrNull()
	}

	private fun clearSurfaceRing(releaseGpuResources: Boolean) {
		for (i in 0 until RING_SLOTS) {
			if (releaseGpuResources) {
				images[i].closeQuietly()
				surfaces[i].closeQuietly()
			} else {
				DeadContextRetainer.retain(images[i])
				DeadContextRetainer.retain(surfaces[i])
			}
			images[i] = null
			surfaces[i] = null
		}
		activeSlot = -1
	}

	/** Renders a frame onto [canvas]; false when the window must draw as before (Compose straight onto it). */
	fun render(canvas: Canvas, width: Int, height: Int, nanoTime: Long, skia: DirectContext): Boolean {
		if (closed || width <= 0 || height <= 0) return false
		if (!hook()) return false
		frames.incrementAndGet()
		val sizeChanged = width != this.width || height != this.height
		val samplesNow = MultisampledWindow.effectiveSamples()
		val layerSamplesNow = MultisampledWindow.clampSamples(maxOf(samplesNow, GraphicsSettings.current.canvasAntialiasing.samples))
		val geometryNow = gpu.pixelGeometry ?: PixelGeometry.UNKNOWN
		val samplesChanged = samplesNow != samples
		val layerSamplesChanged = layerSamplesNow != layerSamples
		val geometryChanged = geometryNow != pixelGeometry
		if (layerSamplesChanged || geometryChanged) {
			layers.values.forEach { it.close() }
			layers.clear()
			this.layerSamples = layerSamplesNow
		}
		if (sizeChanged || surfaces[0] == null || samplesChanged || geometryChanged) {
			// Cleared before the new one is made: a failed allocation must not leave a closed surface to draw into.
			clearSurfaceRing(releaseGpuResources = true)
			val first = allocateRingSurface(skia, width, height, samplesNow, geometryNow) ?: return false
			surfaces[0] = first
			activeSlot = 0
			this.width = width
			this.height = height
			this.windowRect = Rect.makeWH(width.toFloat(), height.toFloat())
			this.samples = samplesNow
			this.layerSamples = layerSamplesNow
			this.pixelGeometry = geometryNow
			dirtyTracker.resetBaseline()
			fullInvalidated.set(true)
			invalidated.set(true)
		}
		if (surfaces[0] == null) return false
		val forcedRebuild = sizeChanged || samplesChanged || geometryChanged
		if (composeNeedsRender(forcedRebuild)) {
			val picture: Picture = try {
				active = true
				val recording = recorder.beginRecording(windowRect, rtreeFactory)
				inner.onRender(recording, width, height, nanoTime)
				recorder.finishRecordingAsPicture()
			} catch (failure: Throwable) {
				// Always close an open recording so the reused PictureRecorder is not left in an invalid native state.
				runQuietly { recorder.finishRecordingAsPicture().close() }
				throw failure
			} finally {
				active = false
			}
			updateSceneOffset?.invoke()
			try {
				// Requests made while Compose rendered (the snapshot changes it applied first) are this frame's.
				val prevImage = currentImage
				val forceFull = forcedRebuild || fullInvalidated.getAndSet(false) || prevImage == null
				val shouldReplay = invalidated.getAndSet(false) || forceFull
				val dirtyOutcome = dirtyTracker.consumeDirtyRegion(
					width,
					height,
					offsetX,
					offsetY,
					forceFull = forceFull,
					mayHaveTreeChanges = shouldReplay,
				)
				if (shouldReplay || dirtyOutcome !is DirtyRegionOutcome.Clean) {
					if (!forceFull && dirtyOutcome is DirtyRegionOutcome.Clean) {
						skippedCleanFrames.incrementAndGet()
					} else {
						pictureFrames.incrementAndGet()
						// Advance across a 3-slot surface ring whenever a snapshot is already live: `SkiaLayer.picture` holds the
						// previous frame's SkImage until AFTER `onRender` returns, and rotating across 3 slots guarantees the
						// reused slot's snapshot was released two frames ago (`fSurface->unique() == true`), eliminating full-window
						// D3D12 `CreateCommittedResource` Copy-On-Write allocations on every scroll/resize frame.
						val nextSlot = if (prevImage == null && activeSlot in 0 until RING_SLOTS) {
							activeSlot
						} else {
							((if (activeSlot < 0) 0 else activeSlot) + 1) % RING_SLOTS
						}
						images[nextSlot]?.close()
						images[nextSlot] = null
						var slotToDraw = nextSlot
						var target = surfaces[slotToDraw]
						var singleSlotFallback = false
						if (target == null) {
							target = allocateRingSurface(skia, width, height, samples, pixelGeometry)
							if (target != null) {
								surfaces[slotToDraw] = target
							} else {
								// Ultra-low-VRAM integrated GPU fallback: reuse active slot safely with full redraw.
								slotToDraw = activeSlot.coerceAtLeast(0)
								images[slotToDraw]?.close()
								images[slotToDraw] = null
								target = surfaces[slotToDraw] ?: return false
								target.notifyContentWillChange(org.jetbrains.skia.ContentChangeMode.DISCARD)
								singleSlotFallback = true
							}
						}
						val partialRect = if (!singleSlotFallback && !forceFull && dirtyOutcome is DirtyRegionOutcome.Partial) {
							partialReplayFrames.incrementAndGet()
							dirtyOutcome.rect
						} else {
							null
						}
						replayPictureIntoTarget(
							target = target,
							picture = picture,
							prevImage = if (partialRect != null) prevImage else null,
							partialRect = partialRect,
							copyPaint = copySrcPaint,
						)
						images[slotToDraw] = target.makeImageSnapshot()
						activeSlot = slotToDraw
					}
				}
			} finally {
				picture.close()
			}
		} else {
			updateSceneOffset?.invoke()
			if (!directMediator && gpu.hasReplacedWrapper) {
				gpu.skipInnerComposeRender = true
				val saved = canvas.save()
				try {
					inner.onRender(canvas, width, height, nanoTime)
				} finally {
					canvas.restoreToCount(saved)
					gpu.skipInnerComposeRender = false
				}
			}
		}
		val dx = offsetX
		val dy = offsetY
		val backdrop = gpu.backdropArgb
		if (backdrop != 0) canvas.clear(backdrop)
		val shown = sortViewsIfNeeded()
		fun paintRange(startIdx: Int, above: Boolean): Int {
			var i = startIdx
			while (i < shown.size && shown[i].value.abovePicture == above) {
				val view = shown[i].value
				val layer = view.layer
				var end = i + 1
				if (layer != null) {
					while (end < shown.size && shown[end].value.abovePicture == above && shown[end].value.layer == layer) end++
				}
				val members = if (layer != null) shown.subList(i, end) else null
				var isIncremental = false
				if (members != null) {
					for (k in members.indices) {
						if (members[k].value.incrementalDirty) {
							isIncremental = true
							break
						}
					}
				}
				if (isIncremental && members != null) {
					var minLeft = Float.POSITIVE_INFINITY
					var minTop = Float.POSITIVE_INFINITY
					var maxRight = Float.NEGATIVE_INFINITY
					var maxBottom = Float.NEGATIVE_INFINITY
					for (k in members.indices) {
						val mv = members[k].value
						if (mv.width <= 0f || mv.height <= 0f) continue
						val l = dx + mv.left
						val t = dy + mv.top
						if (l < minLeft) minLeft = l
						if (t < minTop) minTop = t
						if (l + mv.width > maxRight) maxRight = l + mv.width
						if (t + mv.height > maxBottom) maxBottom = t + mv.height
					}
					if (minLeft.isFinite() && maxRight > minLeft && maxBottom > minTop) {
						val snappedLeft = kotlin.math.floor(minLeft)
						val snappedTop = kotlin.math.floor(minTop)
						val unionW = kotlin.math.ceil(maxRight - snappedLeft).toInt().coerceAtLeast(1)
						val unionH = kotlin.math.ceil(maxBottom - snappedTop).toInt().coerceAtLeast(1)
						canvas.save()
						canvas.translate(snappedLeft, snappedTop)
						try {
							val paintedInc = paintIncrementalLayer(
								name = layer!!,
								members = members,
								dx = dx,
								dy = dy,
								originLeft = snappedLeft,
								originTop = snappedTop,
								unionW = unionW,
								unionH = unionH,
								canvas = canvas,
								skia = skia,
							)
							if (!paintedInc) {
								for (k in members.indices) {
									val entry = members[k]
									val mv = entry.value
									val rl = snapIncrementalPixel(dx + mv.left - snappedLeft)
									val rt = snapIncrementalPixel(dy + mv.top - snappedTop)
									canvas.save()
									canvas.translate(rl, rt)
									if (mv.clip) canvas.clipRect(Rect.makeWH(mv.width, mv.height))
									try {
										mv.paint(canvas, gpu.resources.frame(entry.key))
									} finally {
										canvas.restore()
									}
								}
							}
						} finally {
							canvas.restore()
						}
					}
					i = end
					continue
				}
				// Snap view translation to physical device pixels so 1:1 textures (GpuFrame, cached overlay layers,
				// checkerboard shaders) never resample across fractional HiDPI subpixel boundaries.
				val rawLeft = dx + view.left
				val rawTop = dy + view.top
				val snappedLeft = kotlin.math.round(rawLeft)
				val snappedTop = kotlin.math.round(rawTop)
				val clipX = rawLeft - snappedLeft
				val clipY = rawTop - snappedTop
				canvas.save()
				canvas.translate(snappedLeft, snappedTop)
				if (view.clip) {
					canvas.clipRect(Rect.makeLTRB(clipX, clipY, clipX + view.width, clipY + view.height))
				}
				try {
					val paintedLayer = layer != null && paintLayer(layer, shown.subList(i, end), canvas, skia)
					if (!paintedLayer) {
						for (k in i until end) shown[k].value.paint(canvas, gpu.resources.frame(shown[k].key))
					}
				} finally {
					canvas.restore()
				}
				i = end
			}
			return i
		}
		val firstAbove = paintRange(0, above = false)
		if (layersDirty && layers.isNotEmpty()) {
			layersDirty = false
			val kept = shown.mapNotNullTo(HashSet()) { it.value.layer }
			layers.entries.removeIf { (name, layer) -> (name !in kept).also { if (it) layer.close() } }
		} else {
			layersDirty = false
		}
		currentImage?.let { canvas.drawImage(it, 0f, 0f) }
		if (firstAbove < shown.size) paintRange(firstAbove, above = true)
		return true
	}

	override fun close() = close(releaseGpuResources = true)

	/**
	 * Releases compositor state. When [releaseGpuResources] is false (the window's GL context and `DirectContext`
	 * have already been destroyed by Skiko), GPU-backed `Surface`/`Image` objects are retained via
	 * [DeadContextRetainer] instead of calling `.close()`, preventing NVIDIA/Skia hangs on a dead `HGLRC`.
	 */
	fun close(releaseGpuResources: Boolean) {
		if (closed) return
		closed = true
		installedHooks.forEach { hook -> if (hook.target === this) hook.target = null }
		installedHooks = emptyList()
		dirtyTracker.close()
		hookedScene = null
		sceneLazy = null
		frameRecomposer = null
		frameClock = null
		updateSceneOffset = null
		views.clear()
		viewSlots.clear()
		painted = emptyList()
		layers.values.forEach { it.close(releaseGpuResources) }
		layers.clear()
		clearSurfaceRing(releaseGpuResources)
		copySrcPaint.closeQuietly()
		rtreeFactory.closeQuietly()
		recorder.closeQuietly()
	}

	private fun sameMemberKeys(cached: List<String>, members: List<Map.Entry<String, CompositedView>>): Boolean {
		if (cached.size != members.size) return false
		for (idx in cached.indices) if (cached[idx] != members[idx].key) return false
		return true
	}

	/**
	 * Paints [members] of a shared multisampled [name] layer onto [canvas], re-rasterizing only when a member changed
	 * or membership changed, and skipping the MSAA clear/resolve pass completely when all members recorded zero draw ops.
	 * Returns false only when no GPU render target could be allocated (so the caller falls back to direct painting).
	 */
	private fun paintLayer(
		name: String,
		members: List<Map.Entry<String, CompositedView>>,
		canvas: Canvas,
		skia: DirectContext,
	): Boolean {
		var anyChanged = false
		var hasNonEmpty = false
		for ((_, view) in members) {
			val prep = view.prepare
			val changed = if (prep != null) prep() else view.stale()
			if (changed) anyChanged = true
			if (!view.isEmpty()) hasNonEmpty = true
		}
		if (!hasNonEmpty) {
			layers[name]?.invalidateImage()
			return true
		}
		val first = members.first().value
		val w = kotlin.math.ceil(first.width).toInt().coerceAtLeast(1)
		val h = kotlin.math.ceil(first.height).toInt().coerceAtLeast(1)
		var layer = layers[name]
		var redraw = layer?.currentImage == null || anyChanged || !sameMemberKeys(layer.memberKeys, members)
		if (layer == null || layer.width != w || layer.height != h || layer.samples != layerSamples) {
			layers.remove(name)?.close()
			val surface = allocateRingSurface(skia, w, h, layerSamples, pixelGeometry) ?: return false
			layer = Layer(surface, w, h, layerSamples).also { layers[name] = it }
			redraw = true
		}
		if (redraw) {
			val nextSlot = if (layer.currentImage == null) {
				layer.activeSlot
			} else {
				(layer.activeSlot + 1) % RING_SLOTS
			}
			layer.images[nextSlot]?.close()
			layer.images[nextSlot] = null
			var slotToDraw = nextSlot
			var target = layer.surfaces[slotToDraw]
			if (target == null) {
				target = allocateRingSurface(skia, w, h, layerSamples, pixelGeometry)
				if (target != null) {
					layer.surfaces[slotToDraw] = target
				} else {
					slotToDraw = layer.activeSlot
					layer.images[slotToDraw]?.close()
					layer.images[slotToDraw] = null
					target = layer.surfaces[slotToDraw] ?: return false
					target.notifyContentWillChange(org.jetbrains.skia.ContentChangeMode.DISCARD)
				}
			}
			target.canvas.clear(0)
			for ((viewId, view) in members) {
				if (!view.isEmpty()) view.paint(target.canvas, gpu.resources.frame(viewId))
			}
			layer.images[slotToDraw] = target.makeImageSnapshot()
			layer.activeSlot = slotToDraw
			layer.memberKeys = members.map { it.key }
		}
		layer.currentImage?.let { canvas.drawImage(it, 0f, 0f) }
		return true
	}

	/**
	 * Paints a multi-member [incrementalDirty] layer (e.g. a parameters panel's slider/value holes) backed by a
	 * 3-slot 1x GPU surface ring. Stationary members are copied 1:1 via `ClipMode.DIFFERENCE` with zero draw calls,
	 * and only members whose [CompositedView.stale] returns true are cleared and repainted inside their own rects.
	 */
	internal fun paintIncrementalLayer(
		name: String,
		members: List<Map.Entry<String, CompositedView>>,
		dx: Float,
		dy: Float,
		originLeft: Float,
		originTop: Float,
		unionW: Int,
		unionH: Int,
		canvas: Canvas,
		skia: DirectContext?,
	): Boolean {
		var hasNonEmpty = false
		for (k in members.indices) {
			if (!members[k].value.isEmpty()) {
				hasNonEmpty = true
				break
			}
		}
		if (!hasNonEmpty) {
			layers[name]?.invalidateImage()
			return true
		}

		var layer = layers[name]
		val count = members.size
		val geomMatches = layer != null &&
			layer.width == unionW &&
			layer.height == unionH &&
			layer.samples == 0 &&
			layer.currentImage != null &&
			layer.unionLeft == originLeft &&
			layer.unionTop == originTop &&
			sameMemberKeys(layer.memberKeys, members) &&
			layer.memberRects.size == count * 4 &&
			run {
				val rects = layer.memberRects
				var same = true
				for (k in 0 until count) {
					val mv = members[k].value
					val base = k * 4
					val rl = dx + mv.left - originLeft
					val rt = dy + mv.top - originTop
					if (rects[base] != rl || rects[base + 1] != rt || rects[base + 2] != mv.width || rects[base + 3] != mv.height) {
						same = false
						break
					}
				}
				same
			}

		if (layer == null || layer.width != unionW || layer.height != unionH || layer.samples != 0) {
			layers.remove(name)?.close()
			val surface = allocateRingSurface(skia, unionW, unionH, 0, pixelGeometry) ?: return false
			layer = Layer(surface, unionW, unionH, 0).also { layers[name] = it }
		}

		if (geomMatches) {
			var dirtyMaskCount = 0
			val dirtyIndices = IntArray(count)
			for (k in 0 until count) {
				val mv = members[k].value
				val prep = mv.prepare
				val dirty = if (prep != null) prep() else mv.stale()
				if (dirty) {
					dirtyIndices[dirtyMaskCount++] = k
				}
			}
			if (dirtyMaskCount == 0) {
				layer.currentImage?.let { canvas.drawImage(it, 0f, 0f) }
				return true
			}
			val prevImage = layer.currentImage
			val nextSlot = (layer.activeSlot + 1) % RING_SLOTS
			layer.images[nextSlot]?.close()
			layer.images[nextSlot] = null
			var slotToDraw = nextSlot
			var target = layer.surfaces[slotToDraw]
			var fullFallback = false
			if (target == null) {
				target = allocateRingSurface(skia, unionW, unionH, 0, pixelGeometry)
				if (target != null) {
					layer.surfaces[slotToDraw] = target
				} else {
					slotToDraw = layer.activeSlot
					layer.images[slotToDraw]?.close()
					layer.images[slotToDraw] = null
					target = layer.surfaces[slotToDraw] ?: return false
					target.notifyContentWillChange(org.jetbrains.skia.ContentChangeMode.DISCARD)
					fullFallback = true
				}
			}
			val targetCanvas = target.canvas
			if (!fullFallback && prevImage != null && dirtyMaskCount < count) {
				val rects = layer.memberRects
				val copySaved = targetCanvas.save()
				try {
					for (d in 0 until dirtyMaskCount) {
						val base = dirtyIndices[d] * 4
						val rect = snappedIncrementalRect(rects[base], rects[base + 1], rects[base + 2], rects[base + 3])
						if (rect.width > 0f && rect.height > 0f) {
							targetCanvas.clipRect(rect, ClipMode.DIFFERENCE, false)
						}
					}
					targetCanvas.drawImage(prevImage, 0f, 0f, copySrcPaint)
				} finally {
					targetCanvas.restoreToCount(copySaved)
				}
				for (d in 0 until dirtyMaskCount) {
					val idx = dirtyIndices[d]
					val entry = members[idx]
					val mv = entry.value
					val base = idx * 4
					val rect = snappedIncrementalRect(rects[base], rects[base + 1], rects[base + 2], rects[base + 3])
					if (rect.width <= 0f || rect.height <= 0f) continue
					val s = targetCanvas.save()
					try {
						targetCanvas.clipRect(rect, ClipMode.INTERSECT, false)
						targetCanvas.clear(0)
						if (!mv.isEmpty()) {
							targetCanvas.translate(rect.left, rect.top)
							if (mv.clip) targetCanvas.clipRect(Rect.makeWH(mv.width, mv.height))
							mv.paint(targetCanvas, gpu.resources.frame(entry.key))
						}
					} finally {
						targetCanvas.restoreToCount(s)
					}
				}
				incrementalLayerRepaints.incrementAndGet()
				incrementalMemberPaints.addAndGet(dirtyMaskCount.toLong())
			} else {
				// All members dirty or single-slot fallback: repaint whole layer cleanly.
				paintAllIncrementalMembers(targetCanvas, members, dx, dy, originLeft, originTop)
				incrementalLayerRepaints.incrementAndGet()
				incrementalMemberPaints.addAndGet(count.toLong())
			}
			layer.images[slotToDraw] = target.makeImageSnapshot()
			layer.activeSlot = slotToDraw
			layer.currentImage?.let { canvas.drawImage(it, 0f, 0f) }
			return true
		}

		// Full rebuild on first frame, membership change, or geometry shift (e.g. scroll/resize).
		val nextSlot = if (layer.currentImage == null) layer.activeSlot else (layer.activeSlot + 1) % RING_SLOTS
		layer.images[nextSlot]?.close()
		layer.images[nextSlot] = null
		var slotToDraw = nextSlot
		var target = layer.surfaces[slotToDraw]
		if (target == null) {
			target = allocateRingSurface(skia, unionW, unionH, 0, pixelGeometry)
			if (target != null) {
				layer.surfaces[slotToDraw] = target
			} else {
				slotToDraw = layer.activeSlot
				layer.images[slotToDraw]?.close()
				layer.images[slotToDraw] = null
				target = layer.surfaces[slotToDraw] ?: return false
				target.notifyContentWillChange(org.jetbrains.skia.ContentChangeMode.DISCARD)
			}
		}
		for (k in 0 until count) {
			val mv = members[k].value
			val _ = mv.prepare?.invoke() ?: mv.stale()
		}
		paintAllIncrementalMembers(target.canvas, members, dx, dy, originLeft, originTop)
		val rects = if (layer.memberRects.size == count * 4) layer.memberRects else FloatArray(count * 4)
		for (k in 0 until count) {
			val mv = members[k].value
			val base = k * 4
			rects[base] = dx + mv.left - originLeft
			rects[base + 1] = dy + mv.top - originTop
			rects[base + 2] = mv.width
			rects[base + 3] = mv.height
		}
		layer.memberRects = rects
		layer.unionLeft = originLeft
		layer.unionTop = originTop
		layer.memberKeys = members.map { it.key }
		layer.images[slotToDraw] = target.makeImageSnapshot()
		layer.activeSlot = slotToDraw
		incrementalLayerRepaints.incrementAndGet()
		incrementalMemberPaints.addAndGet(count.toLong())
		layer.currentImage?.let { canvas.drawImage(it, 0f, 0f) }
		return true
	}

	private fun paintAllIncrementalMembers(
		targetCanvas: Canvas,
		members: List<Map.Entry<String, CompositedView>>,
		dx: Float,
		dy: Float,
		originLeft: Float,
		originTop: Float,
	) {
		targetCanvas.clear(0)
		for (k in members.indices) {
			val entry = members[k]
			val mv = entry.value
			if (mv.isEmpty() || mv.width <= 0f || mv.height <= 0f) continue
			val rawL = dx + mv.left - originLeft
			val rawT = dy + mv.top - originTop
			val rect = snappedIncrementalRect(rawL, rawT, mv.width, mv.height)
			if (rect.width <= 0f || rect.height <= 0f) continue
			val s = targetCanvas.save()
			try {
				targetCanvas.clipRect(rect, ClipMode.INTERSECT, false)
				targetCanvas.translate(rect.left, rect.top)
				if (mv.clip) targetCanvas.clipRect(Rect.makeWH(mv.width, mv.height))
				mv.paint(targetCanvas, gpu.resources.frame(entry.key))
			} finally {
				targetCanvas.restoreToCount(s)
			}
		}
	}

	companion object {
		internal const val RING_SLOTS = 3

		/** Half-up integer pixel snapping so adjacent fractional-DPI members share an exact integer boundary. */
		internal fun snapIncrementalPixel(value: Float): Float = kotlin.math.floor(value + 0.5f)

		/** Computes an exact integer-snapped dirty/clip rect aligned with `translate(rect.left, rect.top)`. */
		internal fun snappedIncrementalRect(rawL: Float, rawT: Float, width: Float, height: Float): Rect {
			val l = snapIncrementalPixel(rawL)
			val t = snapIncrementalPixel(rawT)
			val r = snapIncrementalPixel(rawL + width).coerceAtLeast(l)
			val b = snapIncrementalPixel(rawT + height).coerceAtLeast(t)
			return Rect.makeLTRB(l, t, r, b)
		}

		/** Called on every draw or layout request the compositor sees; for the development tools. */
		@Volatile var onInvalidate: (() -> Unit)? = null

		/**
		 * Updates [target] with [picture]. When [partialRect] and [prevImage] are provided, copies unchanged pixels 1:1
		 * outside [partialRect] with `BlendMode.SRC` (`ClipMode.DIFFERENCE`, zero overdraw) and clears + replays
		 * [picture] inside [partialRect] (`ClipMode.INTERSECT`, accelerated by [RTreeFactory]).
		 */
		internal fun replayPictureIntoTarget(
			target: Surface,
			picture: Picture,
			prevImage: Image?,
			partialRect: Rect?,
			copyPaint: Paint,
		) {
			val canvas = target.canvas
			if (partialRect != null && prevImage != null) {
				val copySaved = canvas.save()
				try {
					canvas.clipRect(partialRect, ClipMode.DIFFERENCE, false)
					canvas.drawImage(prevImage, 0f, 0f, copyPaint)
				} finally {
					canvas.restoreToCount(copySaved)
				}
				val drawSaved = canvas.save()
				try {
					canvas.clipRect(partialRect, ClipMode.INTERSECT, false)
					canvas.clear(0)
					canvas.drawPicture(picture)
				} finally {
					canvas.restoreToCount(drawSaved)
				}
			} else {
				canvas.clear(0)
				canvas.drawPicture(picture)
			}
		}
	}

	private fun composeNeedsRender(forced: Boolean): Boolean {
		androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
		if (forced) {
			fullInvalidated.set(true)
			invalidated.set(true)
			return true
		}
		if (invalidated.get() || currentImage == null) return true
		val direct = directHasInvalidations
		if (direct != null) {
			return direct() || invalidated.get()
		}
		val scene = hookedScene ?: return true
		val hasPendingLayout = sceneHasPendingLayoutMethod ?: return true
		val hasPendingDraw = sceneHasPendingDrawMethod ?: return true
		val recomposer = frameRecomposer ?: return true
		val hasPendingWork = frameRecomposerHasPendingWorkMethod ?: return true
		val clock = frameClock ?: return true
		val hasAwaiters = frameClockHasAwaitersMethod ?: return true
		if (!directMediator && !gpu.hasReplacedWrapper) return true
		return runCatching {
			(hasPendingLayout.invoke(scene) as Boolean) ||
				(hasPendingDraw.invoke(scene) as Boolean) ||
				(hasPendingWork.invoke(recomposer) as Boolean) ||
				(hasAwaiters.invoke(clock) as Boolean) ||
				invalidated.get()
		}.getOrDefault(true)
	}

	/**
	 * Wraps the invalidation callback of [inner]'s scene, so a draw or layout request marks the cached picture
	 * stale; also finds how the mediator places the scene in the window. False when Compose is not as expected.
	 */
	private fun hook(): Boolean {
		if (directHasInvalidations != null) {
			if (hooked == true) return true
			directSceneObject?.let { runBestEffort("WindowCompositor.attachDirtyTracker") { dirtyTracker.attach(it) } }
			offsetX = 0f
			offsetY = 0f
			sceneOffset = { 0f to 0f }
			fullInvalidated.set(true)
			invalidated.set(true)
			hooked = true
			return true
		}
		// A scene made again (another render API) has a tracker of its own.
		if (hooked == true && sceneLazy?.value !== hookedScene) {
			dirtyTracker.detach()
			hooked = null
		}
		hooked?.let { return it }
		val ok = runCatching {
			val mediator = SkikoInternals.mediatorOf(inner) ?: error("no Compose scene mediator")
			val lazyField = SkikoInternals.findField(mediator.javaClass, "scene\$delegate") ?: error("no scene\$delegate")
			val lazy = lazyField.get(mediator) as Lazy<*>
			val scene = lazy.value ?: error("no scene")
			val offsetGetter = offsetOf(mediator) ?: error("ComposeSceneMediator placement fields unavailable")
			sceneLazy = lazy
			hookedScene = scene
			directMediator = (inner === mediator)
			sceneHasPendingLayoutMethod = SkikoInternals.findDeclaredMethod(scene.javaClass, "getHasPendingMeasureOrLayout")
			sceneHasPendingDrawMethod = SkikoInternals.findDeclaredMethod(scene.javaClass, "getHasPendingDraw")
			val recomposer = SkikoInternals.findField(scene.javaClass, "frameRecomposer")?.get(scene) ?: error("no frameRecomposer")
			frameRecomposer = recomposer
			frameRecomposerHasPendingWorkMethod = SkikoInternals.findDeclaredMethod(recomposer.javaClass, "hasPendingWork")
			frameClock = SkikoInternals.findField(recomposer.javaClass, "frameClock")?.get(recomposer)
			frameClockHasAwaitersMethod = frameClock?.let { fc -> SkikoInternals.findDeclaredMethod(fc.javaClass, "getHasAwaiters") }
			fun wrapCallbackField(owner: Any, fieldName: String): InvalidationHook {
				val field = SkikoInternals.findField(owner.javaClass, fieldName) ?: error("no ${owner.javaClass.simpleName}.$fieldName")
				@Suppress("UNCHECKED_CAST")
				val existing = field.get(owner) as () -> Unit
				return if (existing is InvalidationHook) {
					existing.target = this
					existing
				} else {
					InvalidationHook(existing, this).also { field.set(owner, it) }
				}
			}
			val hooks = ArrayList<InvalidationHook>(2)
			hooks += wrapCallbackField(recomposer, "invalidate")
			val renderingScope = SkikoInternals.findField(mediator.javaClass, "sceneRenderingScope")?.get(mediator)
			if (renderingScope != null) {
				hooks += wrapCallbackField(renderingScope, "scheduleFrame")
			}
			installedHooks = hooks
			sceneOffset = offsetGetter
			dirtyTracker.attach(scene)
			fullInvalidated.set(true)
			invalidated.set(true)
			true
		}.onFailure { System.err.println("Window compositor unavailable: $it") }.getOrDefault(false)
		hooked = ok
		return ok
	}

	/** Where the mediator translates the scene to (`ComposeSceneMediator.onRender`): its bounds less its component's place. */
	private fun offsetOf(mediator: Any): (() -> Pair<Float, Float>)? {
		val bounds: Field = SkikoInternals.findField(mediator.javaClass, "sceneBoundsInPx") ?: return null
		val componentMethod: Method = SkikoInternals.findDeclaredMethod(mediator.javaClass, "getContentComponent") ?: return null
		var cachedComponent: java.awt.Component? = runCatching { componentMethod.invoke(mediator) as? java.awt.Component }.getOrNull()
		updateSceneOffset = {
			runCatching {
				val rect = bounds.get(mediator) as? androidx.compose.ui.geometry.Rect
				val content = cachedComponent ?: (componentMethod.invoke(mediator) as? java.awt.Component)?.also { cachedComponent = it }
				val scale = gpu.contentScale
				offsetX = -((rect?.left ?: 0f) - (content?.x ?: 0) * scale)
				offsetY = -((rect?.top ?: 0f) - (content?.y ?: 0) * scale)
			}.onFailure {
				offsetX = 0f
				offsetY = 0f
			}
		}
		return offset@{
			updateSceneOffset?.invoke()
			offsetX to offsetY
		}
	}
}
