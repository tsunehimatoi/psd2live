/** Coalesces high-frequency continuous UI drag mutations to at most one snapshot update per frame. */
package io.github.psd2live.render

import io.github.psd2live.util.UiThreadDispatch
import io.github.psd2live.util.runBestEffort


/**
 * Coalesces high-frequency continuous UI drag mutations (1000-8000 Hz mouse splitter / column-width drags) so at most
 * one Compose `SnapshotState` update executes per rendered window frame.
 *
 * In Compose Desktop (`BaseComposeScene.sendPointerEvent`), every raw AWT `MouseEvent` synchronously invokes
 * `doMeasureAndLayout()` whenever a previous event in the same unrendered burst dirtied layout. Accumulating deltas
 * in plain non-snapshot fields during `sendPointerEvent` keeps intermediate events at zero layout cost and flushes the
 * exact summed movement once right before `ComposeScene.render` runs in [WindowGpu].
 */
internal object FrameInputBatcher {
	private class DeltaEntry(
		var total: Float,
		var apply: (Float) -> Unit,
	)

	private class MapDeltaEntry(
		val totals: LinkedHashMap<String, Float>,
		var apply: (Map<String, Float>) -> Unit,
	)

	private val lock = Any()
	private val deltaEntries = LinkedHashMap<Any, DeltaEntry>()
	private val mapDeltaEntries = LinkedHashMap<Any, MapDeltaEntry>()
	private val latestEntries = LinkedHashMap<Any, () -> Unit>()
	private var fallbackScheduled = false

	/** Test hook overriding redraw scheduling when non-null. */
	@Volatile internal var scheduleHookForTest: (() -> Unit)? = null

	fun accumulateDelta(key: Any, delta: Float, apply: (Float) -> Unit) {
		if (delta == 0f || !delta.isFinite()) return
		val needSchedule: Boolean
		synchronized(lock) {
			val wasEmpty = isEmptyLocked()
			val existing = deltaEntries[key]
			if (existing != null) {
				existing.total += delta
				existing.apply = apply
			} else {
				deltaEntries[key] = DeltaEntry(delta, apply)
			}
			needSchedule = wasEmpty
		}
		if (needSchedule) scheduleFlush()
	}

	fun accumulateMapDelta(key: Any, deltas: Map<String, Float>, apply: (Map<String, Float>) -> Unit) {
		if (deltas.isEmpty()) return
		val needSchedule: Boolean
		synchronized(lock) {
			val wasEmpty = isEmptyLocked()
			val existing = mapDeltaEntries[key]
			if (existing != null) {
				for ((k, v) in deltas) {
					if (v != 0f && v.isFinite()) {
						existing.totals[k] = (existing.totals[k] ?: 0f) + v
					}
				}
				existing.apply = apply
			} else {
				val map = LinkedHashMap<String, Float>(deltas.size)
				for ((k, v) in deltas) {
					if (v != 0f && v.isFinite()) map[k] = v
				}
				if (map.isEmpty()) return
				mapDeltaEntries[key] = MapDeltaEntry(map, apply)
			}
			needSchedule = wasEmpty
		}
		if (needSchedule) scheduleFlush()
	}

	fun setLatest(key: Any, apply: () -> Unit) {
		val needSchedule: Boolean
		synchronized(lock) {
			val wasEmpty = isEmptyLocked()
			latestEntries[key] = apply
			needSchedule = wasEmpty
		}
		if (needSchedule) scheduleFlush()
	}

	/** Immediately flushes any pending mutation for [key] (called on drag end / cancel). */
	fun flushKey(key: Any) {
		var deltaToRun: Pair<Float, (Float) -> Unit>? = null
		var mapToRun: Pair<Map<String, Float>, (Map<String, Float>) -> Unit>? = null
		var latestToRun: (() -> Unit)? = null
		synchronized(lock) {
			deltaEntries.remove(key)?.let { entry ->
				if (entry.total != 0f) deltaToRun = entry.total to entry.apply
			}
			mapDeltaEntries.remove(key)?.let { entry ->
				if (entry.totals.isNotEmpty()) mapToRun = HashMap(entry.totals) to entry.apply
			}
			latestToRun = latestEntries.remove(key)
		}
		deltaToRun?.let { (total, fn) -> fn(total) }
		mapToRun?.let { (map, fn) -> fn(map) }
		latestToRun?.invoke()
	}

	/** Drops any pending unapplied mutation for [key] without executing it. */
	fun cancelKey(key: Any) {
		synchronized(lock) {
			deltaEntries.remove(key)
			mapDeltaEntries.remove(key)
			latestEntries.remove(key)
		}
	}

	/** Flushes all pending batched input updates right before a window frame renders. */
	fun flushAll() {
		var deltas: List<Pair<Float, (Float) -> Unit>> = emptyList()
		var maps: List<Pair<Map<String, Float>, (Map<String, Float>) -> Unit>> = emptyList()
		var latests: List<() -> Unit> = emptyList()
		synchronized(lock) {
			fallbackScheduled = false
			if (isEmptyLocked()) return
			if (deltaEntries.isNotEmpty()) {
				deltas = deltaEntries.values.mapNotNull { e -> if (e.total != 0f) e.total to e.apply else null }
				deltaEntries.clear()
			}
			if (mapDeltaEntries.isNotEmpty()) {
				maps = mapDeltaEntries.values.mapNotNull { e ->
					if (e.totals.isNotEmpty()) HashMap(e.totals) to e.apply else null
				}
				mapDeltaEntries.clear()
			}
			if (latestEntries.isNotEmpty()) {
				latests = ArrayList(latestEntries.values)
				latestEntries.clear()
			}
		}
		for ((total, fn) in deltas) runBestEffort("FrameInputBatcher.flushDelta") { fn(total) }
		for ((map, fn) in maps) runBestEffort("FrameInputBatcher.flushMapDelta") { fn(map) }
		for (fn in latests) runBestEffort("FrameInputBatcher.flushLatest") { fn() }
	}

	private fun isEmptyLocked(): Boolean =
		deltaEntries.isEmpty() && mapDeltaEntries.isEmpty() && latestEntries.isEmpty()

	private fun scheduleFlush() {
		val testHook = scheduleHookForTest
		if (testHook != null) {
			testHook()
			return
		}
		if (SkiaGpu.hasActiveCompositor()) {
			SkiaGpu.requestAllRedraws()
		} else {
			val postFallback = synchronized(lock) {
				if (fallbackScheduled) false else {
					fallbackScheduled = true
					true
				}
			}
			if (postFallback) {
				UiThreadDispatch.post { flushAll() }
			}
		}
	}
}
