/** Window-scoped GPU-resident mipmapped ArtMesh thumbnail atlas service. */
package io.github.psd2live.render

import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.rig.model.AlphaBlendMode
import io.github.psd2live.rig.model.BlendMode as RigBlendMode
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.RigDeformedGeometry
import org.jetbrains.skia.BlendMode as SkiaBlendMode
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceOrigin
import io.github.psd2live.util.UiThreadDispatch
import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import java.awt.image.BufferedImage
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Size-independent cache key for a GPU-resident mipmapped ArtMesh thumbnail.
 * Because the GPU thumbnail atlas carries hardware mipmaps, one master `128x128` slot serves
 * every UI display size (14dp..128dp) and continuous live resizing with zero re-rendering.
 */
data class GpuThumbKey(
	val pageIdentity: Int,
	val pageContentKey: String,
	val drawableId: String,
	val meshFingerprint: Long,
	val deformerChainSignature: Int,
) {
	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is GpuThumbKey) return false
		if (drawableId != other.drawableId ||
			meshFingerprint != other.meshFingerprint ||
			deformerChainSignature != other.deformerChainSignature
		) return false
		val hasKey = pageContentKey.isNotEmpty()
		val otherHasKey = other.pageContentKey.isNotEmpty()
		if (hasKey != otherHasKey) return false
		return if (hasKey) pageContentKey == other.pageContentKey else pageIdentity == other.pageIdentity
	}

	override fun hashCode(): Int {
		val hasKey = pageContentKey.isNotEmpty()
		var h = if (hasKey) 1 else 0
		h = 31 * h + if (hasKey) pageContentKey.hashCode() else pageIdentity
		h = 31 * h + drawableId.hashCode()
		h = 31 * h + meshFingerprint.hashCode()
		h = 31 * h + deformerChainSignature
		return h
	}
}

/** One resolved GPU-resident mipmapped slot inside a shared [GpuThumbnailAtlas] page. */
data class GpuThumbSlot(
	val image: SkiaImage,
	val srcLeft: Float,
	val srcTop: Float,
	val srcWidth: Float,
	val srcHeight: Float,
)

/** Render descriptor queued from Compose to [WindowGpu]'s GPU render turn. */
class GpuThumbRequest(
	val key: GpuThumbKey,
	val pageImage: BufferedImage,
	val drawable: Drawable,
	val restWorldPositions: FloatArray,
)

/**
 * Window-scoped GPU Thumbnail Atlas service:
 * - Renders ArtMesh thumbnails **100% on the GPU** via the window's existing `CanvasRenderer` and
 *   [SharedPageTextureRegistry] (reusing already-resident VRAM atlas page textures with **0 CPU copies**,
 *   **0 CPU triangle rasterization**, and **0 `readPixels()` readbacks**).
 * - Packs up to 64 `128x128` thumbnails per `1024x1024` **hardware-mipmapped** Skia GPU `Surface`
 *   (`shouldCreateWithMips = true`, ~5.3 MB VRAM/page), so Compose draws the entire hierarchy tree from
 *   one shared GPU texture with smooth trilinear Mipmap scaling at any real-time size.
 * - Drains queued requests in batches per GPU turn and fires one single UI notification per batch.
 */
object GpuThumbnailService {
	internal const val SLOT_PX = 128
	private const val SLOT_PAD = 4
	private const val INNER_PX = SLOT_PX - SLOT_PAD * 2
	private const val GRID_COLS = 8
	private const val SLOTS_PER_PAGE = GRID_COLS * GRID_COLS
	private const val PAGE_PX = SLOT_PX * GRID_COLS
	private const val MAX_PAGES = 8
	private const val BATCH_PER_TURN = 24
	private const val SCRATCH_VIEW_ID = "__psd2live_gpu_thumb_scratch__"
	private const val RETIRE_DELAY_TURNS = 4

	internal val serviceKey = Any()
	private val emptyIntArray = IntArray(0)
	private val queueLock = Any()
	private val windowStates = WeakHashMap<WindowGpu, WindowThumbState>()

	internal class WindowThumbState {
		val slots = ConcurrentHashMap<GpuThumbKey, GpuThumbSlot>()
		val pending = ConcurrentLinkedQueue<GpuThumbRequest>()
		val pendingKeys = ConcurrentHashMap<GpuThumbKey, Boolean>()
		val batchListeners: MutableSet<() -> Unit> = ConcurrentHashMap.newKeySet()
		val scheduled = AtomicBoolean(false)
		val notifyPending = AtomicBoolean(false)
	}

	private fun stateFor(gpu: WindowGpu): WindowThumbState = synchronized(queueLock) {
		windowStates.getOrPut(gpu) { WindowThumbState() }
	}

	/**
	 * Whether GPU thumbnail atlas rendering is active for [gpu].
	 * Disabled under [RenderPath.SOFTWARE_CANVAS] / [RenderPath.SOFTWARE] (including
	 * [GraphicsStartupRecovery.Step.SAFE_OPENGL]) and after a fatal [CanvasGpu.failed] error so
	 * `nativeGpu` / `p2l_gpu` is never initialized or invoked in software-canvas mode.
	 */
	fun isEnabled(gpu: WindowGpu?): Boolean =
		gpu != null &&
			gpu.valid() &&
			gpu.gl33Supported &&
			GraphicsSettings.current.renderPath == RenderPath.GPU &&
			!CanvasGpu.failed

	/** O(1) lock-free lookup of a ready GPU-resident thumbnail slot. */
	fun peek(gpu: WindowGpu, key: GpuThumbKey): GpuThumbSlot? {
		if (!isEnabled(gpu)) return null
		val slot = stateFor(gpu).slots[key] ?: return null
		return if (slot.image.isClosed) null else slot
	}

	/**
	 * Enqueues [request] for batched GPU rendering on [gpu]'s render thread.
	 * Every distinct [onBatchReady] listener registered across callers (e.g. hierarchy viewport and
	 * Compose [ArtMeshPreview] icons) is notified on the EDT once a batch completes.
	 */
	fun request(gpu: WindowGpu, request: GpuThumbRequest, onBatchReady: () -> Unit) {
		if (!isEnabled(gpu)) return
		val state = stateFor(gpu)
		state.batchListeners.add(onBatchReady)
		val existing = state.slots[request.key]
		if (existing != null && !existing.image.isClosed) {
			notifyBatchListeners(state)
			return
		}
		if (state.pendingKeys.putIfAbsent(request.key, java.lang.Boolean.TRUE) != null) {
			scheduleDrain(gpu, state)
			return
		}
		state.pending.offer(request)
		scheduleDrain(gpu, state)
	}

	private fun notifyBatchListeners(state: WindowThumbState) {
		if (state.batchListeners.isEmpty()) return
		if (!state.notifyPending.compareAndSet(false, true)) return
		UiThreadDispatch.post {
			state.notifyPending.set(false)
			val listeners = if (state.pending.isEmpty()) {
				val out = ArrayList<() -> Unit>(state.batchListeners.size)
				val iter = state.batchListeners.iterator()
				while (iter.hasNext()) {
					out.add(iter.next())
					iter.remove()
				}
				out
			} else {
				state.batchListeners.toList()
			}
			for (listener in listeners) {
				runBestEffort("GpuThumbnailService.notifyBatchListeners") { listener() }
			}
		}
	}

	private fun scheduleDrain(gpu: WindowGpu, state: WindowThumbState) {
		if (!isEnabled(gpu)) {
			state.pending.clear()
			state.pendingKeys.clear()
			state.batchListeners.clear()
			return
		}
		if (!state.scheduled.compareAndSet(false, true)) return
		gpu.post { resources ->
			try {
				if (!isEnabled(gpu)) {
					state.pending.clear()
					state.pendingKeys.clear()
					state.batchListeners.clear()
					return@post
				}
				val atlas = resources.service(serviceKey) { GpuThumbnailAtlas(resources, state.slots) }
				val resolved = atlas.drainBatch(state, gpu.renderTurnCount.get())
				if (resolved > 0) {
					notifyBatchListeners(state)
				}
			} finally {
				state.scheduled.set(false)
				if (!state.pending.isEmpty() && isEnabled(gpu)) {
					scheduleDrain(gpu, state)
				}
			}
		}
	}

	/** Advances retired-snapshot reclamation on window render turns even when thumbnail draining is idle. */
	internal fun onWindowRenderTurn(gpu: WindowGpu, frameId: Long) {
		val atlas = gpu.resources.serviceOrNull(serviceKey) as? GpuThumbnailAtlas ?: return
		if (!atlas.hasRetiredSnapshots()) return
		atlas.advanceTurn(frameId)
	}

	internal fun pendingCountForTest(gpu: WindowGpu): Int = stateFor(gpu).pending.size

	internal fun clearForTesting() {
		synchronized(queueLock) {
			for (st in windowStates.values) {
				st.slots.clear()
				st.pending.clear()
				st.pendingKeys.clear()
				st.batchListeners.clear()
			}
			windowStates.clear()
		}
	}

	internal class AtlasPageState(
		val surface: Surface,
		var snapshot: SkiaImage? = null,
		var dirty: Boolean = false,
	) {
		val slotKeys = arrayOfNulls<GpuThumbKey>(SLOTS_PER_PAGE)
		val slotRects = arrayOfNulls<FloatArray>(SLOTS_PER_PAGE) // [srcLeft, srcTop, srcWidth, srcHeight]
		var nextFree = 0
	}

	private class RetiredImage(val image: SkiaImage, val retireAtTurn: Long)

	internal class GpuThumbnailAtlas(
		private val resources: GpuResources,
		private val publishedSlots: ConcurrentHashMap<GpuThumbKey, GpuThumbSlot>,
	) : ContextBoundService {
		private val pages = ArrayList<AtlasPageState>(2)
		private val lruOrder = LinkedHashMap<GpuThumbKey, Pair<Int, Int>>(128, 0.75f, true) // key -> (pageIdx, slotIdx)
		private val retired = ArrayDeque<RetiredImage>()
		private var turnCounter = 0L
		private var lastFrameId = Long.MIN_VALUE
		private val clearPaint = SkiaPaint().apply { blendMode = SkiaBlendMode.CLEAR }
		private val copyPaint = SkiaPaint().apply {
			blendMode = SkiaBlendMode.SRC
			isAntiAlias = false
		}

		internal fun hasRetiredSnapshots(): Boolean = retired.isNotEmpty()

		internal fun retiredCountForTest(): Int = retired.size

		internal fun advanceTurn(frameId: Long) {
			if (frameId != Long.MIN_VALUE && frameId == lastFrameId) return
			if (frameId != Long.MIN_VALUE) lastFrameId = frameId
			turnCounter++
			reclaimRetired()
		}

		fun drainBatch(state: WindowThumbState, frameId: Long = Long.MIN_VALUE): Int {
			advanceTurn(frameId)
			var rendered = 0
			var resolved = 0
			while (rendered < BATCH_PER_TURN) {
				val req = state.pending.poll() ?: break
				state.pendingKeys.remove(req.key)
				val existing = publishedSlots[req.key]
				if (existing != null && !existing.image.isClosed) {
					resolved++
					continue
				}
				if (renderOne(req)) {
					rendered++
					resolved++
				}
			}
			if (rendered > 0) {
				publishDirtyPages()
			}
			return resolved
		}

		private fun renderOne(req: GpuThumbRequest): Boolean {
			val mesh = req.drawable.mesh ?: return false
			val worldPositions = req.restWorldPositions
			val vertexCount = mesh.vertexCount
			if (vertexCount <= 0 || mesh.indices.size < 3 || worldPositions.size < vertexCount * 2) return false

			var minX = Float.POSITIVE_INFINITY
			var maxX = Float.NEGATIVE_INFINITY
			var minY = Float.POSITIVE_INFINITY
			var maxY = Float.NEGATIVE_INFINITY
			for (idx in mesh.indices) {
				if (idx < 0 || idx >= vertexCount) continue
				val x = worldPositions[idx * 2]
				val y = worldPositions[idx * 2 + 1]
				if (!x.isFinite() || !y.isFinite()) continue
				if (x < minX) minX = x
				if (x > maxX) maxX = x
				if (y < minY) minY = y
				if (y > maxY) maxY = y
			}
			val spanX = maxX - minX
			val spanY = maxY - minY
			if (!spanX.isFinite() || !spanY.isFinite() || spanX <= 1e-4f || spanY <= 1e-4f) return false

			val scale = INNER_PX.toFloat() / maxOf(spanX, spanY)
			val outW = (spanX * scale).roundToInt().coerceIn(1, INNER_PX)
			val outH = (spanY * scale).roundToInt().coerceIn(1, INNER_PX)
			// NativeCanvasRenderer maps world (x, y) -> (offsetX + x*scale, offsetY - y*scale).
			val scaleD = scale.toDouble()
			val viewport = CanvasViewport(
				scale = scaleD,
				offsetX = outW * 0.5 - (minX + maxX) * 0.5 * scaleD,
				offsetY = outH * 0.5 + (minY + maxY) * 0.5 * scaleD,
				canvasWidth = outW.toFloat(),
				canvasHeight = outH.toFloat(),
			)
			val singleDrawable = req.drawable
			val snapshot = RenderRigSnapshot(listOf(req.pageImage), listOf(singleDrawable))
			val geometry = RigDeformedGeometry(
				worldPositions = mapOf(singleDrawable.id to worldPositions),
				opacity = mapOf(singleDrawable.id to 1f),
				drawOrder = mapOf(singleDrawable.id to 0f),
				multiplyColor = emptyMap(),
				screenColor = emptyMap(),
			)
			val draw = ArtworkDraw(
				drawableId = singleDrawable.id,
				page = 0,
				opacity = 1f,
				tintColor = 0,
				tintAlpha = 0f,
				maskIds = emptyList(),
				maskPages = emptyIntArray,
				invertMask = false,
				blendMode = RigBlendMode.Normal,
				alphaBlend = AlphaBlendMode.Over,
				multiply = ColorRgb.MultiplyIdentity,
				screen = ColorRgb.ScreenIdentity,
			)
			val scene = CanvasScene(
				width = outW,
				height = outH,
				viewport = viewport,
				rig = snapshot,
				geometry = geometry,
				draws = listOf(draw),
			)
			val frame = runCatching {
				resources.render(
					viewId = SCRATCH_VIEW_ID,
					width = outW,
					height = outH,
					bottomUp = false,
					quality = TargetQuality.NONE,
				) { target ->
					resources.canvasRenderer.draw(SCRATCH_VIEW_ID, scene, target)
				}
			}.getOrNull() ?: return false

			val (pageIdx, slotIdx) = allocateSlot(req.key) ?: return false
			val page = pages[pageIdx]
			val col = slotIdx % GRID_COLS
			val row = slotIdx / GRID_COLS
			val slotX = (col * SLOT_PX).toFloat()
			val slotY = (row * SLOT_PX).toFloat()
			val dstLeft = slotX + SLOT_PAD
			val dstTop = slotY + SLOT_PAD

			val canvas = page.surface.canvas
			canvas.drawRect(SkiaRect.makeXYWH(slotX, slotY, SLOT_PX.toFloat(), SLOT_PX.toFloat()), clearPaint)
			canvas.drawImageRect(
				frame.image,
				SkiaRect.makeXYWH(0f, 0f, outW.toFloat(), outH.toFloat()),
				SkiaRect.makeXYWH(dstLeft, dstTop, outW.toFloat(), outH.toFloat()),
				copyPaint,
			)
			resources.markNativeSkiaReadPending()
			// Flush deferred Skia drawImageRect on OpenGL, Metal, and D3D12 before the next batch iteration
			// overwrites the reused SCRATCH_VIEW_ID resolve texture.
			resources.flushPendingNativeSkiaReads()
			page.slotKeys[slotIdx] = req.key
			page.slotRects[slotIdx] = floatArrayOf(dstLeft, dstTop, outW.toFloat(), outH.toFloat())
			page.dirty = true
			return true
		}

		private fun allocateSlot(key: GpuThumbKey): Pair<Int, Int>? {
			lruOrder[key]?.let { return it }
			for (pIdx in pages.indices) {
				val p = pages[pIdx]
				if (p.nextFree < SLOTS_PER_PAGE) {
					val slotIdx = p.nextFree++
					val loc = pIdx to slotIdx
					lruOrder[key] = loc
					return loc
				}
			}
			if (pages.size < MAX_PAGES) {
				val surface = createAtlasSurface() ?: return null
				val pIdx = pages.size
				val p = AtlasPageState(surface)
				pages.add(p)
				val slotIdx = p.nextFree++
				val loc = pIdx to slotIdx
				lruOrder[key] = loc
				return loc
			}
			// Recycle least-recently-used slot cleanly when all MAX_PAGES are full.
			val eldest = lruOrder.entries.iterator().takeIf { it.hasNext() }?.next() ?: return null
			val oldKey = eldest.key
			val loc = eldest.value
			lruOrder.remove(oldKey)
			publishedSlots.remove(oldKey)
			lruOrder[key] = loc
			return loc
		}

		private fun createAtlasSurface(): Surface? {
			val skia = resources.skia
			if (skia.isClosed) return null
			val info = ImageInfo(PAGE_PX, PAGE_PX, ColorType.RGBA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
			return runCatching {
				Surface.makeRenderTarget(skia, false, info, 0, SurfaceOrigin.TOP_LEFT, null, true)
			}.getOrNull() ?: runCatching {
				Surface.makeRenderTarget(skia, false, info, 0, SurfaceOrigin.TOP_LEFT, null, false)
			}.getOrNull()
		}

		private fun publishDirtyPages() {
			for (page in pages) {
				if (!page.dirty) continue
				page.dirty = false
				val nextSnap = runCatching { page.surface.makeImageSnapshot() }.getOrNull() ?: continue
				page.snapshot?.let { prev -> retired.addLast(RetiredImage(prev, turnCounter + RETIRE_DELAY_TURNS)) }
				page.snapshot = nextSnap
				for (slotIdx in 0 until SLOTS_PER_PAGE) {
					val k = page.slotKeys[slotIdx] ?: continue
					val r = page.slotRects[slotIdx] ?: continue
					publishedSlots[k] = GpuThumbSlot(nextSnap, r[0], r[1], r[2], r[3])
				}
			}
		}

		private fun reclaimRetired() {
			while (retired.isNotEmpty() && retired.first().retireAtTurn <= turnCounter) {
				retired.removeFirst().image.closeQuietly()
			}
		}

		internal fun addPageForTest(surface: Surface, snapshot: SkiaImage?, retiredImage: SkiaImage?, key: GpuThumbKey) {
			val pageIdx = pages.size
			val page = AtlasPageState(surface, snapshot = snapshot)
			page.slotKeys[0] = key
			page.nextFree = 1
			pages.add(page)
			lruOrder[key] = pageIdx to 0
			if (snapshot != null) {
				publishedSlots[key] = GpuThumbSlot(snapshot, 0f, 0f, 16f, 16f)
			}
			if (retiredImage != null) {
				retired.addLast(RetiredImage(retiredImage, turnCounter + RETIRE_DELAY_TURNS))
			}
		}

		override fun close() = close(releaseGpuResources = true)

		override fun closeWithoutContext() = close(releaseGpuResources = false)

		internal fun close(releaseGpuResources: Boolean) {
			for (key in lruOrder.keys) publishedSlots.remove(key)
			lruOrder.clear()
			if (releaseGpuResources) {
				runQuietly { resources.release(SCRATCH_VIEW_ID) }
			}
			while (retired.isNotEmpty()) {
				val img = retired.removeFirst().image
				if (releaseGpuResources) img.closeQuietly() else DeadContextRetainer.retain(img)
			}
			for (page in pages) {
				val snap = page.snapshot
				page.snapshot = null
				if (releaseGpuResources) {
					snap.closeQuietly()
					page.surface.closeQuietly()
				} else {
					DeadContextRetainer.retain(snap)
					DeadContextRetainer.retain(page.surface)
				}
			}
			pages.clear()
			clearPaint.closeQuietly()
			copyPaint.closeQuietly()
		}
	}
}
