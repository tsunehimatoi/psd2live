/**
 * Lock-free-read live parameter pose bridge backed by primitive SoA arrays for zero-allocation reads.
 */
package io.github.psd2live.ui.state

import io.github.psd2live.format.model.Parameter as IrParameter
import io.github.psd2live.rig.live.INVALID_SLOT
import io.github.psd2live.rig.live.LiveParameterBus
import io.github.psd2live.rig.live.ParameterSlotTable
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.document.ParameterKind

/**
 * Lock-free-read, zero-allocation live parameter pose bridge backed by [LiveParameterBus] SoA primitive arrays.
 *
 * UI holes read directly from primitive `FloatArray` / `ByteArray` / `IntArray` fields during `WindowCompositor`
 * draws without touching Compose `SnapshotState` or allocating `Map` / boxed `Float` / `ParameterId` wrappers.
 */
internal class LivePoseChannel {
	private class SlotState(
		val generation: Int,
		val table: ParameterSlotTable,
		val bus: LiveParameterBus,
		val livePresent: ByteArray,
		val authoredPresent: ByteArray,
		val defaults: FloatArray,
		val lastEffective: FloatArray,
		val slotVersions: IntArray,
	) {
		companion object {
			val Empty = SlotState(
				generation = 0,
				table = ParameterSlotTable.Empty,
				bus = LiveParameterBus.fromTable(ParameterSlotTable.Empty),
				livePresent = ByteArray(0),
				authoredPresent = ByteArray(0),
				defaults = FloatArray(0),
				lastEffective = FloatArray(0),
				slotVersions = IntArray(0),
			)
		}
	}

	private val writeLock = Any()
	private var generationCounter: Int = 0

	@Volatile private var lastParamsRef: List<Parameter>? = null
	@Volatile private var lastAuthoredRef: Map<ParameterId, Float>? = null

	@Volatile private var state: SlotState = SlotState.Empty

	// Writer-only stamp arrays (guarded by writeLock) so updates never bulk-zero live/authored presence bitmaps.
	private var authoredSlotStamp: IntArray = IntArray(0)
	private var authoredWriteStamp: Int = 0
	private var liveSlotStamp: IntArray = IntArray(0)
	private var liveWriteStamp: Int = 0
	private var lastFastLiveKeyArray: Array<ParameterId>? = null
	private var lastFastLiveTable: ParameterSlotTable? = null
	private var lastFastLiveSlots: IntArray = IntArray(0)

	@Volatile var liveActive: Boolean = false
		private set
	@Volatile var liveVersion: Long = 0L
		private set
	@Volatile var scrubVersion: Long = 0L
		private set

	@Volatile private var fallbackLive: Map<ParameterId, Float> = emptyMap()
	@Volatile private var fallbackScrub: Map<ParameterId, Float> = emptyMap()
	@Volatile private var fallbackAuthored: Map<ParameterId, Float> = emptyMap()

	fun syncParameters(parameters: List<Parameter>) {
		if (parameters === lastParamsRef) return
		synchronized(writeLock) {
			if (parameters === lastParamsRef) return
			val irParams = ArrayList<IrParameter>(parameters.size)
			val seen = HashSet<String>(parameters.size * 2)
			for (p in parameters) {
				if (seen.add(p.id.raw)) {
					irParams.add(
						IrParameter(
							id = p.id.raw,
							name = p.name,
							min = p.min,
							max = p.max,
							default = p.default,
							repeat = p.repeat,
							blend = p.kind == ParameterKind.BLEND_SHAPE,
						),
					)
				}
			}
			val table = ParameterSlotTable.fromParameters(irParams)
			val nextBus = LiveParameterBus.fromTable(table)
			val nextLivePresent = ByteArray(table.count)
			val nextAuthoredPresent = ByteArray(table.count)
			val nextDefaults = FloatArray(table.count) { i -> irParams.getOrNull(i)?.default ?: 0f }

			// Re-project any current authored/live/scrub state into the new slot layout.
			for ((id, v) in fallbackAuthored) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) {
					nextBus.authoredValues[slot] = v
					nextAuthoredPresent[slot] = 1
				}
			}
			for ((id, v) in fallbackLive) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) {
					nextBus.drivenValues[slot] = v
					nextLivePresent[slot] = 1
				}
			}
			for ((id, v) in fallbackScrub) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) {
					nextBus.setOverride(slot, v)
				}
			}

			val nextGen = ++generationCounter
			val nextEffective = FloatArray(table.count) { i ->
				computeEffective(nextBus, nextLivePresent, nextAuthoredPresent, nextDefaults, liveActive, i)
			}
			val nextVersions = IntArray(table.count) { 1 }
			authoredSlotStamp = IntArray(table.count)
			authoredWriteStamp = 0
			liveSlotStamp = IntArray(table.count)
			liveWriteStamp = 0
			state = SlotState(
				generation = nextGen,
				table = table,
				bus = nextBus,
				livePresent = nextLivePresent,
				authoredPresent = nextAuthoredPresent,
				defaults = nextDefaults,
				lastEffective = nextEffective,
				slotVersions = nextVersions,
			)
			lastParamsRef = parameters
		}
	}

	private fun computeEffective(
		b: LiveParameterBus,
		lp: ByteArray,
		ap: ByteArray,
		defaults: FloatArray,
		active: Boolean,
		slot: Int,
	): Float {
		if ((b.flags[slot] and LiveParameterBus.FLAG_OVERRIDDEN) != 0) return b.overrideValues[slot]
		if (active && lp[slot] != 0.toByte()) return b.drivenValues[slot]
		if (ap[slot] != 0.toByte()) return b.authoredValues[slot]
		return defaults[slot]
	}

	private fun touchSlotVersion(current: SlotState, slot: Int) {
		val next = computeEffective(current.bus, current.livePresent, current.authoredPresent, current.defaults, liveActive, slot)
		val prev = current.lastEffective[slot]
		val changed = if (next.isFinite() && prev.isFinite()) {
			kotlin.math.abs(next - prev) > VALUE_CHANGE_EPS
		} else {
			next.toRawBits() != prev.toRawBits()
		}
		if (changed) {
			current.lastEffective[slot] = next
			current.slotVersions[slot] = current.slotVersions[slot] + 1
		}
	}

	private fun refreshAllSlotVersions(current: SlotState) {
		for (i in 0 until current.bus.count) touchSlotVersion(current, i)
	}

	private fun nextStamp(stamps: IntArray, current: Int): Int {
		val next = current + 1
		if (next != 0) return next
		stamps.fill(0)
		return 1
	}

	fun syncAuthored(authored: Map<ParameterId, Float>) {
		if (authored === lastAuthoredRef) return
		synchronized(writeLock) {
			if (authored === lastAuthoredRef) return
			fallbackAuthored = authored
			val current = state
			val table = current.table
			val b = current.bus
			val ap = current.authoredPresent
			val stamp = nextStamp(authoredSlotStamp, authoredWriteStamp)
			authoredWriteStamp = stamp
			for ((id, v) in authored) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) {
					b.authoredValues[slot] = v
					ap[slot] = 1
					authoredSlotStamp[slot] = stamp
					touchSlotVersion(current, slot)
				}
			}
			for (i in ap.indices) {
				if (ap[i] != 0.toByte() && authoredSlotStamp[i] != stamp) {
					ap[i] = 0
					touchSlotVersion(current, i)
				}
			}
			lastAuthoredRef = authored
		}
	}

	fun publishLivePose(live: Map<ParameterId, Float>) {
		synchronized(writeLock) {
			fallbackLive = live
			val current = state
			val lp = current.livePresent
			if (live.isEmpty()) {
				val wasActive = liveActive
				liveActive = false
				lp.fill(0)
				if (wasActive) {
					refreshAllSlotVersions(current)
					liveVersion++
				}
				return
			}
			val table = current.table
			val b = current.bus
			val wasActive = liveActive
			liveActive = true
			val stamp = nextStamp(liveSlotStamp, liveWriteStamp)
			liveWriteStamp = stamp
			if (live is io.github.psd2live.rig.model.ParameterFloatMap) {
				val keys = live.keyArray
				val vals = live.valuesArray
				val slots = if (lastFastLiveKeyArray === keys && lastFastLiveTable === table) {
					lastFastLiveSlots
				} else {
					IntArray(keys.size) { i -> table.slotOf(keys[i].raw) }.also {
						lastFastLiveKeyArray = keys
						lastFastLiveTable = table
						lastFastLiveSlots = it
					}
				}
				val driven = b.drivenValues
				val stamps = liveSlotStamp
				for (i in slots.indices) {
					val slot = slots[i]
					if (slot >= 0) {
						driven[slot] = vals[i]
						lp[slot] = 1
						stamps[slot] = stamp
						touchSlotVersion(current, slot)
					}
				}
			} else {
				for ((id, v) in live) {
					val slot = table.slotOf(id.raw)
					if (slot >= 0) {
						b.drivenValues[slot] = v
						lp[slot] = 1
						liveSlotStamp[slot] = stamp
						touchSlotVersion(current, slot)
					}
				}
			}
			for (i in lp.indices) {
				if (lp[i] != 0.toByte() && liveSlotStamp[i] != stamp) {
					lp[i] = 0
					touchSlotVersion(current, i)
				}
			}
			if (!wasActive) refreshAllSlotVersions(current)
			liveVersion++
		}
	}

	fun setScrubValues(changed: Map<ParameterId, Float>, fullOverrides: Map<ParameterId, Float>) {
		synchronized(writeLock) {
			fallbackScrub = fullOverrides
			val current = state
			val table = current.table
			val b = current.bus
			for ((id, v) in changed) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) {
					b.setOverride(slot, v)
					touchSlotVersion(current, slot)
				}
			}
			scrubVersion++
		}
	}

	fun clearScrubValues() {
		synchronized(writeLock) {
			fallbackScrub = emptyMap()
			val current = state
			current.bus.clearAllOverrides()
			refreshAllSlotVersions(current)
			scrubVersion++
		}
	}

	/**
	 * Atomically promotes [committed] scrub overrides into authored and live-driven slots before clearing scrub
	 * overrides so releasing a slider never flashes a 1-frame snap-back to an older authored/physics frame.
	 */
	fun commitScrubValues(committed: Map<ParameterId, Float>, syncedAuthored: Map<ParameterId, Float>? = null) {
		if (committed.isEmpty()) {
			clearScrubValues()
			return
		}
		synchronized(writeLock) {
			val resolvedAuthored = syncedAuthored ?: (fallbackAuthored + committed)
			fallbackAuthored = resolvedAuthored
			lastAuthoredRef = resolvedAuthored
			val current = state
			val table = current.table
			val b = current.bus
			val ap = current.authoredPresent
			val lp = current.livePresent
			for ((id, v) in committed) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) {
					if (slot < b.authoredValues.size) b.authoredValues[slot] = v
					if (slot < ap.size) ap[slot] = 1
					if (liveActive && slot < lp.size && lp[slot] != 0.toByte() && slot < b.drivenValues.size) {
						b.drivenValues[slot] = v
					}
				}
			}
			if (liveActive && fallbackLive.isNotEmpty()) {
				fallbackLive = fallbackLive + committed
			}
			fallbackScrub = emptyMap()
			b.clearAllOverrides()
			refreshAllSlotVersions(current)
			scrubVersion++
		}
	}

	fun hasScrub(): Boolean = fallbackScrub.isNotEmpty()

	inline fun forEachScrubValue(action: (ParameterId, Float) -> Unit) {
		val scrub = fallbackScrub
		if (scrub.isEmpty()) return
		for ((id, value) in scrub) action(id, value)
	}

	fun slotOf(id: ParameterId): Int = state.table.slotOf(id.raw)

	/**
	 * Monotonic per-slot value version packed with table generation (`(generation << 32) | slotVersion`).
	 * Increments only when the parameter's effective value changes by more than [VALUE_CHANGE_EPS].
	 */
	fun slotVersionAt(slot: Int): Long {
		val current = state
		if (slot != INVALID_SLOT && slot in 0 until current.slotVersions.size) {
			return (current.generation.toLong() shl 32) or (current.slotVersions[slot].toLong() and 0xFFFF_FFFFL)
		}
		return (liveVersion * 31L) xor scrubVersion
	}

	/** Hot-path O(1) array read with zero allocations: scrub > live > authored > [defaultValue]. */
	fun readValueAtSlot(slot: Int, id: ParameterId, defaultValue: Float): Float {
		val current = state
		val b = current.bus
		val lp = current.livePresent
		val ap = current.authoredPresent
		if (slot != INVALID_SLOT && slot in 0 until b.count) {
			if ((b.flags[slot] and LiveParameterBus.FLAG_OVERRIDDEN) != 0) {
				return b.overrideValues[slot]
			}
			if (liveActive && slot < lp.size && lp[slot] != 0.toByte()) {
				return b.drivenValues[slot]
			}
			if (slot < ap.size && ap[slot] != 0.toByte()) {
				return b.authoredValues[slot]
			}
			return defaultValue
		}
		fallbackScrub[id]?.let { return it }
		if (liveActive) fallbackLive[id]?.let { return it }
		return fallbackAuthored[id] ?: defaultValue
	}

	fun readValue(id: ParameterId, defaultValue: Float): Float =
		readValueAtSlot(slotOf(id), id, defaultValue)

	companion object {
		private const val VALUE_CHANGE_EPS = 1e-6f
	}
}
