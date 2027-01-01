/**
 * Tracks dirty Compose `OwnedLayer` and composited hole bounds for partial window surface updates.
 */
package io.github.psd2live.render

import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.boundsInRoot
import io.github.psd2live.util.runBestEffort
import org.jetbrains.skia.Rect as SkiaRect
import java.lang.reflect.Field
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Outcome of evaluating which physical device-pixel region of [WindowCompositor]'s cached surface changed this frame. */
internal sealed interface DirtyRegionOutcome {
	/** Entire window surface must be cleared and re-rasterized (first frame, resize, popup layer, or >= 72% dirty area). */
	data object FullWindow : DirtyRegionOutcome

	/** Zero layers and zero composited holes changed visually. */
	data object Clean : DirtyRegionOutcome

	/** Only [rect] (integer device-pixel snapped, `< 72%` of window area) needs clearing and `SkRTree` picture replay. */
	data class Partial(val rect: SkiaRect) : DirtyRegionOutcome
}

/**
 * Sound, zero-extra-VRAM dirty-region tracker for Compose Desktop's `CanvasLayersComposeScene`.
 *
 * Soundness invariants:
 * 1. Captures every `OwnedLayer` dirtied during recomposition, `withFrameNanos`, layout, or draw by wrapping
 *    `OwnedLayerManagerImpl.dirtyLayers` in [DirtyLayerCaptureList] before `OwnedLayerManagerImpl.draw` clears it,
 *    preserving any `postponedDirtyLayers` queued at the tail of `draw` for the next frame.
 * 2. Diffs all placed `OwnedLayer`s (`NodeCoordinator.boundsInRoot()` + [GraphicsLayer] transform/alpha/blend/filter
 *    fingerprint) against the previous frame to catch `OwnedLayer.move`, `updateLayerProperties`, newly mounted layers,
 *    and unplaced/destroyed layers.
 * 3. Any `OwnedLayer` with `clip == false`, `shadowElevation > 0f`, or `renderEffect != null` automatically expands its
 *    effective containment bounds up to its nearest enclosing `clip == true` `OwnedLayer` (such as a clipped Dock panel
 *    or `LazyColumn` viewport, or the full window if unclipped to the root), making out-of-bounds stale pixels
 *    impossible by construction.
 * 4. Whenever any popup/menu/tooltip/dialog `AttachedComposeSceneLayer` is active (or just closed from the previous
 *    frame), or `sceneOffset` is non-zero, conservatively returns [DirtyRegionOutcome.FullWindow].
 */
internal class SceneDirtyRegionTracker : AutoCloseable {
	private class LayerRecord(
		var left: Float = 0f,
		var top: Float = 0f,
		var right: Float = 0f,
		var bottom: Float = 0f,
		var rawLeft: Float = 0f,
		var rawTop: Float = 0f,
		var rawRight: Float = 0f,
		var rawBottom: Float = 0f,
		var propHash: Long = 0L,
	)

	private class DirtyLayerCaptureList(
		val original: MutableList<Any?>,
		captured: IdentityHashMap<Any, Boolean>,
	) : MutableList<Any?> by original {
		@Volatile private var captured: IdentityHashMap<Any, Boolean>? = captured
		@Volatile var overflowed: Boolean = false
			private set

		fun detach() {
			captured = null
			overflowed = false
		}

		fun consumeOverflow(): Boolean {
			val had = overflowed
			overflowed = false
			return had
		}

		private fun capture(element: Any?) {
			if (element == null) return
			val map = captured ?: return
			if (map.size < MAX_CAPTURED_DIRTY) {
				map[element] = java.lang.Boolean.TRUE
			} else {
				overflowed = true
			}
		}

		override fun add(element: Any?): Boolean {
			capture(element)
			return original.add(element)
		}

		override fun add(index: Int, element: Any?) {
			capture(element)
			original.add(index, element)
		}

		override fun addAll(elements: Collection<Any?>): Boolean {
			for (el in elements) capture(el)
			return original.addAll(elements)
		}

		override fun addAll(index: Int, elements: Collection<Any?>): Boolean {
			for (el in elements) capture(el)
			return original.addAll(index, elements)
		}

		override fun set(index: Int, element: Any?): Any? {
			capture(element)
			return original.set(index, element)
		}
	}

	private var attachedScene: Any? = null
	private var attachFailed = false
	private var rootNode: Any? = null
	private var sceneLayers: List<*>? = null
	private var ownedLayerManager: Any? = null
	private var dirtyLayersField: Field? = null
	private var installedList: DirtyLayerCaptureList? = null

	private var isVirtualField: Field? = null
	private var nodesField: Field? = null
	private var outerCoordinatorField: Field? = null
	private var layerField: Field? = null
	private var wrappedField: Field? = null
	private var foldedChildrenField: Field? = null
	private var vectorField: Field? = null
	private var vectorContentField: Field? = null
	private var vectorSizeField: Field? = null
	private var graphicsLayerField: Field? = null
	private var graphicsLayerFieldResolved = false

	private val capturedDirty = IdentityHashMap<Any, Boolean>(128)
	private var prevLayers = IdentityHashMap<Any, LayerRecord>(128)
	private var currLayers = IdentityHashMap<Any, LayerRecord>(128)
	private val recordPool = ArrayDeque<LayerRecord>(128)

	private var hadSceneLayersLastFrame = false
	private var hasBaselineSnapshot = false

	private var holeDirtyMinX = Float.POSITIVE_INFINITY
	private var holeDirtyMinY = Float.POSITIVE_INFINITY
	private var holeDirtyMaxX = Float.NEGATIVE_INFINITY
	private var holeDirtyMaxY = Float.NEGATIVE_INFINITY
	private val holeLock = Any()

	internal fun isAttachedForTest(): Boolean = attachedScene != null && !attachFailed

	internal fun capturedDirtyCountForTest(): Int = capturedDirty.size

	fun recordHoleBounds(left: Float, top: Float, right: Float, bottom: Float) {
		if (right <= left || bottom <= top) return
		synchronized(holeLock) {
			if (left < holeDirtyMinX) holeDirtyMinX = left
			if (top < holeDirtyMinY) holeDirtyMinY = top
			if (right > holeDirtyMaxX) holeDirtyMaxX = right
			if (bottom > holeDirtyMaxY) holeDirtyMaxY = bottom
		}
	}

	fun resetBaseline() {
		hasBaselineSnapshot = false
		recycleAll(prevLayers)
		recycleAll(currLayers)
		synchronized(holeLock) { clearHoleBoundsLocked() }
	}

	private fun clearHoleBoundsLocked() {
		holeDirtyMinX = Float.POSITIVE_INFINITY
		holeDirtyMinY = Float.POSITIVE_INFINITY
		holeDirtyMaxX = Float.NEGATIVE_INFINITY
		holeDirtyMaxY = Float.NEGATIVE_INFINITY
	}

	fun attach(scene: Any): Boolean {
		if (attachedScene === scene) return !attachFailed
		detach()
		attachedScene = scene
		attachFailed = false
		val ok = runCatching {
			val mainOwner = SkikoInternals.findField(scene.javaClass, "mainOwner")?.get(scene) ?: return@runCatching false
			val layers = SkikoInternals.findField(scene.javaClass, "layers")?.get(scene) as? List<*> ?: return@runCatching false
			val ownerImpl = SkikoInternals.findField(mainOwner.javaClass, "_owner")?.get(mainOwner) ?: return@runCatching false
			val root = SkikoInternals.findField(ownerImpl.javaClass, "root")?.get(ownerImpl) ?: return@runCatching false
			if (root !is LayoutInfo) return@runCatching false
			val layerMgr = SkikoInternals.findField(mainOwner.javaClass, "ownedLayerManager")?.get(mainOwner) ?: return@runCatching false
			val dlField = SkikoInternals.findField(layerMgr.javaClass, "dirtyLayers") ?: return@runCatching false
			@Suppress("UNCHECKED_CAST")
			val rawDirtyList = dlField.get(layerMgr) as? MutableList<Any?> ?: return@runCatching false

			val lnClass = root.javaClass
			val virtF = SkikoInternals.findField(lnClass, "isVirtual") ?: return@runCatching false
			val nodesF = SkikoInternals.findField(lnClass, "nodes") ?: return@runCatching false
			val foldedF = SkikoInternals.findField(lnClass, "_foldedChildren") ?: return@runCatching false
			val nodeChain = nodesF.get(root) ?: return@runCatching false
			val outerCoordF = SkikoInternals.findField(nodeChain.javaClass, "outerCoordinator") ?: return@runCatching false
			val outerCoord = outerCoordF.get(nodeChain) ?: return@runCatching false
			if (outerCoord !is LayoutCoordinates) return@runCatching false
			val layerF = SkikoInternals.findField(outerCoord.javaClass, "layer") ?: return@runCatching false
			val wrappedF = SkikoInternals.findField(outerCoord.javaClass, "wrapped") ?: return@runCatching false

			val foldedObj = foldedF.get(root) ?: return@runCatching false
			val vecF = SkikoInternals.findField(foldedObj.javaClass, "vector") ?: return@runCatching false
			val vecObj = vecF.get(foldedObj) ?: return@runCatching false
			val vecContentF = SkikoInternals.findField(vecObj.javaClass, "content") ?: return@runCatching false
			val vecSizeF = SkikoInternals.findField(vecObj.javaClass, "size") ?: return@runCatching false

			val unwrapped = if (rawDirtyList is DirtyLayerCaptureList) rawDirtyList.original else rawDirtyList
			capturedDirty.clear()
			for (i in 0 until unwrapped.size) {
				unwrapped[i]?.let { capturedDirty[it] = java.lang.Boolean.TRUE }
			}
			val capture = DirtyLayerCaptureList(unwrapped, capturedDirty)
			dlField.set(layerMgr, capture)

			rootNode = root
			sceneLayers = layers
			ownedLayerManager = layerMgr
			dirtyLayersField = dlField
			installedList = capture
			isVirtualField = virtF
			nodesField = nodesF
			outerCoordinatorField = outerCoordF
			layerField = layerF
			wrappedField = wrappedF
			foldedChildrenField = foldedF
			vectorField = vecF
			vectorContentField = vecContentF
			vectorSizeField = vecSizeF
			graphicsLayerField = null
			graphicsLayerFieldResolved = false
			hadSceneLayersLastFrame = layers.isNotEmpty()
			resetBaseline()
			true
		}.getOrDefault(false)
		if (!ok) {
			attachFailed = true
			detachInstalledListOnly()
		}
		return ok
	}

	/**
	 * Evaluates the dirty region right after `ComposeScene.render` finishes recording a frame.
	 */
	fun consumeDirtyRegion(
		windowWidth: Int,
		windowHeight: Int,
		offsetX: Float,
		offsetY: Float,
		forceFull: Boolean,
		mayHaveTreeChanges: Boolean = true,
	): DirtyRegionOutcome {
		if (attachFailed || rootNode == null || windowWidth <= 0 || windowHeight <= 0) {
			synchronized(holeLock) { clearHoleBoundsLocked() }
			return DirtyRegionOutcome.FullWindow
		}
		val w = windowWidth.toFloat()
		val h = windowHeight.toFloat()

		var holeMinX: Float
		var holeMinY: Float
		var holeMaxX: Float
		var holeMaxY: Float
		synchronized(holeLock) {
			holeMinX = holeDirtyMinX
			holeMinY = holeDirtyMinY
			holeMaxX = holeDirtyMaxX
			holeMaxY = holeDirtyMaxY
			clearHoleBoundsLocked()
		}

		val popupLayersNow = sceneLayers?.isNotEmpty() == true
		val popupFallback = popupLayersNow || hadSceneLayersLastFrame
		hadSceneLayersLastFrame = popupLayersNow
		val nonZeroSceneOffset = abs(offsetX) > 0.01f || abs(offsetY) > 0.01f
		val captureOverflowed = installedList?.consumeOverflow() == true
		val mustFull = forceFull || !hasBaselineSnapshot || popupFallback || nonZeroSceneOffset || captureOverflowed

		// O(1) fast path: when Compose reported zero snapshot/layout invalidations, zero OwnedLayers were
		// dirtied, and no composited hole moved, skip the full reflective LayoutNode tree walk completely.
		if (!mustFull && !mayHaveTreeChanges && capturedDirty.isEmpty() && holeMaxX <= holeMinX) {
			val capture = installedList
			if (capture != null) {
				val orig = capture.original
				for (i in 0 until orig.size) {
					orig[i]?.let { capturedDirty[it] = java.lang.Boolean.TRUE }
				}
			}
			return DirtyRegionOutcome.Clean
		}

		var dirtyMinX = if (holeMaxX > holeMinX) holeMinX + offsetX else Float.POSITIVE_INFINITY
		var dirtyMinY = if (holeMaxY > holeMinY) holeMinY + offsetY else Float.POSITIVE_INFINITY
		var dirtyMaxX = if (holeMaxX > holeMinX) holeMaxX + offsetX else Float.NEGATIVE_INFINITY
		var dirtyMaxY = if (holeMaxY > holeMinY) holeMaxY + offsetY else Float.NEGATIVE_INFINITY
		var rootOrUnsupportedDirty = false

		fun unionRect(l: Float, t: Float, r: Float, b: Float) {
			if (r <= l || b <= t) return
			if (l < dirtyMinX) dirtyMinX = l
			if (t < dirtyMinY) dirtyMinY = t
			if (r > dirtyMaxX) dirtyMaxX = r
			if (b > dirtyMaxY) dirtyMaxY = b
		}

		val root = rootNode!!
		val virtF = isVirtualField!!
		val nodesF = nodesField!!
		val outerCoordF = outerCoordinatorField!!
		val layerF = layerField!!
		val wrappedF = wrappedField!!
		val foldedF = foldedChildrenField!!
		val vecF = vectorField!!
		val vecContentF = vectorContentField!!
		val vecSizeF = vectorSizeField!!

		fun walk(node: Any, clipL: Float, clipT: Float, clipR: Float, clipB: Float, isRoot: Boolean) {
			val isVirtual = virtF.getBoolean(node)
			if (!isVirtual) {
				val info = node as? LayoutInfo ?: run {
					rootOrUnsupportedDirty = true
					return
				}
				if (!info.isPlaced) return
			}

			var curClipL = clipL
			var curClipT = clipT
			var curClipR = clipR
			var curClipB = clipB

			if (!isVirtual) {
				val chain = nodesF.get(node)
				var coord = if (chain != null) outerCoordF.get(chain) else null
				var firstLayerOnNode = true
				while (coord != null) {
					val ownedLayer = layerF.get(coord)
					if (ownedLayer != null) {
						val gl = resolveGraphicsLayer(ownedLayer)
						if (gl == null) {
							rootOrUnsupportedDirty = true
							return
						}
						val isRootLayer = isRoot && firstLayerOnNode
						firstLayerOnNode = false
						if (isRootLayer) {
							val hash = computePropHash(gl)
							val prev = prevLayers.remove(ownedLayer)
							if (!mustFull && (capturedDirty.containsKey(ownedLayer) || (prev != null && prev.propHash != hash))) {
								rootOrUnsupportedDirty = true
							}
							val rec = obtainRecord(0f, 0f, w, h, 0f, 0f, w, h, hash)
							currLayers[ownedLayer] = rec
							if (prev != null) recycleRecord(prev)
						} else {
							val lc = coord as? LayoutCoordinates
							if (lc == null || !lc.isAttached) {
								rootOrUnsupportedDirty = true
								return
							}
							val raw = lc.boundsInRoot()
							val rl = raw.left
							val rt = raw.top
							val rr = raw.right
							val rb = raw.bottom
							val clippedSelf = gl.clip && gl.shadowElevation <= 0f && gl.renderEffect == null
							val effL: Float
							val effT: Float
							val effR: Float
							val effB: Float
							if (clippedSelf) {
								effL = max(curClipL, rl)
								effT = max(curClipT, rt)
								effR = min(curClipR, rr)
								effB = min(curClipB, rb)
								curClipL = effL
								curClipT = effT
								curClipR = effR
								curClipB = effB
							} else {
								// Unclipped layer or shadow/renderEffect: bound soundly by nearest enclosing clipped ancestor.
								effL = curClipL
								effT = curClipT
								effR = curClipR
								effB = curClipB
							}
							val hash = computePropHash(gl)
							val prev = prevLayers.remove(ownedLayer)
							if (!mustFull && !rootOrUnsupportedDirty) {
								if (prev == null) {
									unionRect(effL, effT, effR, effB)
								} else {
									val movedOrChanged = capturedDirty.containsKey(ownedLayer) ||
										prev.propHash != hash ||
										abs(prev.rawLeft - rl) > 0.05f ||
										abs(prev.rawTop - rt) > 0.05f ||
										abs(prev.rawRight - rr) > 0.05f ||
										abs(prev.rawBottom - rb) > 0.05f ||
										abs(prev.left - effL) > 0.05f ||
										abs(prev.top - effT) > 0.05f ||
										abs(prev.right - effR) > 0.05f ||
										abs(prev.bottom - effB) > 0.05f
									if (movedOrChanged) {
										unionRect(prev.left, prev.top, prev.right, prev.bottom)
										unionRect(effL, effT, effR, effB)
									}
								}
							}
							val rec = obtainRecord(effL, effT, effR, effB, rl, rt, rr, rb, hash)
							currLayers[ownedLayer] = rec
							if (prev != null) recycleRecord(prev)
						}
					}
					coord = wrappedF.get(coord)
				}
			}

			val folded = foldedF.get(node) ?: return
			val vector = vecF.get(folded) ?: return
			val size = vecSizeF.getInt(vector)
			if (size <= 0) return
			val content = vecContentF.get(vector) as? Array<*> ?: return
			for (i in 0 until min(size, content.size)) {
				val child = content[i] ?: continue
				walk(child, curClipL, curClipT, curClipR, curClipB, isRoot = false)
				if (rootOrUnsupportedDirty && mustFull) return
			}
		}

		try {
			walk(root, 0f, 0f, w, h, isRoot = true)
		} catch (_: Throwable) {
			rootOrUnsupportedDirty = true
		}

		// Any layer placed on Frame N-1 that was unplaced/recycled/destroyed on Frame N dirties its old bounds.
		if (!mustFull && !rootOrUnsupportedDirty && prevLayers.isNotEmpty()) {
			for (removed in prevLayers.values) {
				unionRect(removed.left, removed.top, removed.right, removed.bottom)
			}
		}
		recycleAll(prevLayers)
		val swapped = prevLayers
		prevLayers = currLayers
		currLayers = swapped

		// Re-seed capturedDirty with any postponedDirtyLayers queued at the end of OwnedLayerManagerImpl.draw.
		capturedDirty.clear()
		val capture = installedList
		if (capture != null) {
			val orig = capture.original
			for (i in 0 until orig.size) {
				orig[i]?.let { capturedDirty[it] = java.lang.Boolean.TRUE }
			}
		}
		hasBaselineSnapshot = !rootOrUnsupportedDirty

		if (mustFull || rootOrUnsupportedDirty) {
			return DirtyRegionOutcome.FullWindow
		}
		if (dirtyMaxX <= dirtyMinX || dirtyMaxY <= dirtyMinY) {
			return DirtyRegionOutcome.Clean
		}

		// Pad by 2 physical px for AA filter fringes and snap outward to exact integer device pixels so hardware
		// DIFFERENCE and INTERSECT scissor rects meet with zero fractional seam or double-blending.
		val snappedL = floor(dirtyMinX - 2f).coerceIn(0f, w)
		val snappedT = floor(dirtyMinY - 2f).coerceIn(0f, h)
		val snappedR = ceil(dirtyMaxX + 2f).coerceIn(0f, w)
		val snappedB = ceil(dirtyMaxY + 2f).coerceIn(0f, h)
		val dirtyW = snappedR - snappedL
		val dirtyH = snappedB - snappedT
		if (dirtyW <= 0f || dirtyH <= 0f) {
			return DirtyRegionOutcome.Clean
		}
		if (dirtyW * dirtyH >= w * h * MAX_PARTIAL_AREA_RATIO) {
			return DirtyRegionOutcome.FullWindow
		}
		return DirtyRegionOutcome.Partial(SkiaRect.makeLTRB(snappedL, snappedT, snappedR, snappedB))
	}

	private fun resolveGraphicsLayer(ownedLayer: Any): GraphicsLayer? {
		if (!graphicsLayerFieldResolved) {
			graphicsLayerField = SkikoInternals.findField(ownedLayer.javaClass, "graphicsLayer")
			graphicsLayerFieldResolved = true
		}
		val f = graphicsLayerField ?: return null
		if (!f.declaringClass.isInstance(ownedLayer)) return null
		return runCatching { f.get(ownedLayer) as? GraphicsLayer }.getOrNull()
	}

	private fun computePropHash(gl: GraphicsLayer): Long {
		var h = 1125899906842597L
		h = h * 31L + gl.topLeft.packedValue
		h = h * 31L + gl.size.packedValue
		h = h * 31L + gl.alpha.toRawBits().toLong()
		h = h * 31L + gl.scaleX.toRawBits().toLong()
		h = h * 31L + gl.scaleY.toRawBits().toLong()
		h = h * 31L + gl.translationX.toRawBits().toLong()
		h = h * 31L + gl.translationY.toRawBits().toLong()
		h = h * 31L + gl.rotationX.toRawBits().toLong()
		h = h * 31L + gl.rotationY.toRawBits().toLong()
		h = h * 31L + gl.rotationZ.toRawBits().toLong()
		h = h * 31L + gl.shadowElevation.toRawBits().toLong()
		h = h * 31L + (if (gl.clip) 1L else 0L)
		h = h * 31L + gl.blendMode.hashCode().toLong()
		h = h * 31L + (gl.colorFilter?.hashCode()?.toLong() ?: 0L)
		h = h * 31L + (gl.renderEffect?.hashCode()?.toLong() ?: 0L)
		return h
	}

	private fun obtainRecord(
		l: Float, t: Float, r: Float, b: Float,
		rl: Float, rt: Float, rr: Float, rb: Float,
		hash: Long,
	): LayerRecord {
		val rec = recordPool.removeLastOrNull() ?: LayerRecord()
		rec.left = l
		rec.top = t
		rec.right = r
		rec.bottom = b
		rec.rawLeft = rl
		rec.rawTop = rt
		rec.rawRight = rr
		rec.rawBottom = rb
		rec.propHash = hash
		return rec
	}

	private fun recycleRecord(record: LayerRecord) {
		if (recordPool.size < 512) recordPool.addLast(record)
	}

	private fun recycleAll(map: IdentityHashMap<Any, LayerRecord>) {
		if (map.isEmpty()) return
		for (rec in map.values) recycleRecord(rec)
		map.clear()
	}

	private fun detachInstalledListOnly() {
		val mgr = ownedLayerManager
		val field = dirtyLayersField
		val installed = installedList
		if (installed != null) {
			installed.detach()
		}
		if (mgr != null && field != null && installed != null) {
			runBestEffort("SceneDirtyRegionTracker.detach") {
				if (field.get(mgr) === installed) {
					field.set(mgr, installed.original)
				}
			}
		}
		installedList = null
		ownedLayerManager = null
		dirtyLayersField = null
	}

	fun detach() {
		detachInstalledListOnly()
		attachedScene = null
		attachFailed = false
		rootNode = null
		sceneLayers = null
		capturedDirty.clear()
		resetBaseline()
	}

	override fun close() {
		detach()
		recordPool.clear()
	}

	companion object {
		/** Above 72% window coverage, a single unclipped full-surface clear + drawPicture is faster than two scissor passes. */
		internal const val MAX_PARTIAL_AREA_RATIO = 0.72f

		/** Upper bound on unconsumed dirty-layer captures to guarantee bounded heap retention; overflow falls back to FullWindow. */
		private const val MAX_CAPTURED_DIRTY = 4096
	}
}
