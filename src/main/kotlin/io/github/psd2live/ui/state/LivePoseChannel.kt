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
	private val writeLock = Any()

	@Volatile private var lastParamsRef: List<Parameter>? = null
	@Volatile private var lastAuthoredRef: Map<ParameterId, Float>? = null

	@Volatile private var slotTable: ParameterSlotTable = ParameterSlotTable.Empty
	@Volatile private var bus: LiveParameterBus = LiveParameterBus.fromTable(ParameterSlotTable.Empty)
	@Volatile private var livePresent: ByteArray = ByteArray(0)
	@Volatile private var authoredPresent: ByteArray = ByteArray(0)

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

			slotTable = table
			bus = nextBus
			livePresent = nextLivePresent
			authoredPresent = nextAuthoredPresent
			lastParamsRef = parameters
		}
	}

	fun syncAuthored(authored: Map<ParameterId, Float>) {
		if (authored === lastAuthoredRef) return
		synchronized(writeLock) {
			if (authored === lastAuthoredRef) return
			fallbackAuthored = authored
			val table = slotTable
			val b = bus
			val ap = authoredPresent
			ap.fill(0)
			for ((id, v) in authored) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) {
					b.authoredValues[slot] = v
					ap[slot] = 1
				}
			}
			lastAuthoredRef = authored
		}
	}

	fun publishLivePose(live: Map<ParameterId, Float>) {
		synchronized(writeLock) {
			fallbackLive = live
			val lp = livePresent
			if (live.isEmpty()) {
				val wasActive = liveActive
				liveActive = false
				lp.fill(0)
				if (wasActive) liveVersion++
				return
			}
			val table = slotTable
			val b = bus
			lp.fill(0)
			for ((id, v) in live) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) {
					b.drivenValues[slot] = v
					lp[slot] = 1
				}
			}
			liveActive = true
			liveVersion++
		}
	}

	fun setScrubValues(changed: Map<ParameterId, Float>, fullOverrides: Map<ParameterId, Float>) {
		synchronized(writeLock) {
			fallbackScrub = fullOverrides
			val table = slotTable
			val b = bus
			for ((id, v) in changed) {
				val slot = table.slotOf(id.raw)
				if (slot >= 0) b.setOverride(slot, v)
			}
			scrubVersion++
		}
	}

	fun clearScrubValues() {
		synchronized(writeLock) {
			fallbackScrub = emptyMap()
			bus.clearAllOverrides()
			scrubVersion++
		}
	}

	fun hasScrub(): Boolean = fallbackScrub.isNotEmpty()

	inline fun forEachScrubValue(action: (ParameterId, Float) -> Unit) {
		val scrub = fallbackScrub
		if (scrub.isEmpty()) return
		for ((id, value) in scrub) action(id, value)
	}

	fun slotOf(id: ParameterId): Int = slotTable.slotOf(id.raw)

	/** Hot-path O(1) array read with zero allocations: scrub > live > authored > [defaultValue]. */
	fun readValueAtSlot(slot: Int, id: ParameterId, defaultValue: Float): Float {
		val b = bus
		val lp = livePresent
		val ap = authoredPresent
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
}
