/**
 * High-frequency Structure-of-Arrays (SoA) parameter bus for live evaluation and UI rendering.
 */
package io.github.psd2live.rig.live

import io.github.psd2live.format.model.RigIR
import kotlin.math.abs

/**
 * High-frequency Structure-of-Arrays (SoA) parameter bus for live evaluation and UI rendering.
 *
 * All per-parameter arrays are indexed by contiguous slot `0 until count` from [slots], avoiding
 * per-frame `Map<ParameterId, Float>` allocations and reactive snapshot churn.
 *
 * - [authoredValues] stores the user/document pose value.
 * - [overrideValues] stores transient preview overrides when [FLAG_OVERRIDDEN] is set.
 * - [drivenValues] is overwritten in place during [EvaluationGraph] execution (motion, physics,
 *   links/constraints) while respecting [FLAG_LOCKED].
 */
public class LiveParameterBus(public val slots: ParameterSlotTable) {
	public val count: Int get() = slots.count

	public val authoredValues: FloatArray = FloatArray(count)
	public val drivenValues: FloatArray = FloatArray(count)
	public val minValues: FloatArray = FloatArray(count)
	public val maxValues: FloatArray = FloatArray(count)
	public val defaultValues: FloatArray = FloatArray(count)
	public val overrideValues: FloatArray = FloatArray(count)
	public val flags: IntArray = IntArray(count)

	init {
		slots.initBusArrays(
			minOut = minValues,
			maxOut = maxValues,
			defaultOut = defaultValues,
			authoredOut = authoredValues,
			drivenOut = drivenValues,
			flagsOut = flags,
		)
		syncOnKeyStopFlags()
	}

	/** Normalizes [value] for [slot], wrapping when [FLAG_REPEAT] is set or clamping to `[min, max]`. */
	public fun normalizeValue(slot: Int, value: Float): Float {
		if (!value.isFinite()) return defaultValues[slot]
		val lo = minValues[slot]
		val hi = maxValues[slot]
		if (lo >= hi) return lo
		if ((flags[slot] and FLAG_REPEAT) != 0) {
			if (value in lo..hi) return value
			val span = hi - lo
			var wrapped = (value - lo) % span
			if (wrapped < 0f) wrapped += span
			return (lo + wrapped).coerceIn(lo, hi)
		}
		return value.coerceIn(lo, hi)
	}

	public fun hasFlag(slot: Int, flag: Int): Boolean = (flags[slot] and flag) != 0

	public fun setFlag(slot: Int, flag: Int, enabled: Boolean) {
		flags[slot] = if (enabled) flags[slot] or flag else flags[slot] and flag.inv()
	}

	public fun isLocked(slot: Int): Boolean = (flags[slot] and FLAG_LOCKED) != 0

	public fun setLocked(slot: Int, locked: Boolean) {
		setFlag(slot, FLAG_LOCKED, locked)
	}

	public fun setLocked(parameterId: String, locked: Boolean): Boolean {
		val slot = slots.slotOf(parameterId)
		if (slot < 0) return false
		setLocked(slot, locked)
		return true
	}

	public fun isOverridden(slot: Int): Boolean = (flags[slot] and FLAG_OVERRIDDEN) != 0

	public fun setOverride(slot: Int, value: Float) {
		val normalized = normalizeValue(slot, value)
		overrideValues[slot] = normalized
		flags[slot] = flags[slot] or FLAG_OVERRIDDEN
		updateOnKeyStopFlag(slot, normalized)
	}

	public fun setOverride(parameterId: String, value: Float): Boolean {
		val slot = slots.slotOf(parameterId)
		if (slot < 0) return false
		setOverride(slot, value)
		return true
	}

	public fun clearOverride(slot: Int) {
		flags[slot] = flags[slot] and FLAG_OVERRIDDEN.inv()
		overrideValues[slot] = 0f
		updateOnKeyStopFlag(slot, authoredValues[slot])
	}

	public fun clearOverride(parameterId: String): Boolean {
		val slot = slots.slotOf(parameterId)
		if (slot < 0) return false
		clearOverride(slot)
		return true
	}

	public fun clearAllOverrides() {
		for (slot in 0 until count) {
			if ((flags[slot] and FLAG_OVERRIDDEN) != 0) {
				flags[slot] = flags[slot] and FLAG_OVERRIDDEN.inv()
				overrideValues[slot] = 0f
				updateOnKeyStopFlag(slot, authoredValues[slot])
			}
		}
	}

	public fun isHidden(slot: Int): Boolean = (flags[slot] and FLAG_HIDDEN) != 0

	public fun setHidden(slot: Int, hidden: Boolean) {
		setFlag(slot, FLAG_HIDDEN, hidden)
	}

	public fun setHidden(parameterId: String, hidden: Boolean): Boolean {
		val slot = slots.slotOf(parameterId)
		if (slot < 0) return false
		setHidden(slot, hidden)
		return true
	}

	public fun isKeyedAtCurrent(slot: Int): Boolean = (flags[slot] and FLAG_KEYED_AT_CURRENT) != 0

	public fun setKeyedAtCurrent(slot: Int, keyed: Boolean) {
		setFlag(slot, FLAG_KEYED_AT_CURRENT, keyed)
	}

	public fun hasBindings(slot: Int): Boolean = (flags[slot] and FLAG_HAS_BINDINGS) != 0

	public fun setHasBindings(slot: Int, bound: Boolean) {
		setFlag(slot, FLAG_HAS_BINDINGS, bound)
	}

	public fun isRepeat(slot: Int): Boolean = (flags[slot] and FLAG_REPEAT) != 0

	public fun isOnKeyStop(slot: Int): Boolean = (flags[slot] and FLAG_ON_KEY_STOP) != 0

	/** Returns the base pose value before hooks: [overrideValues] when overridden, else [authoredValues]. */
	public fun effectiveBaseValue(slot: Int): Float =
		if ((flags[slot] and FLAG_OVERRIDDEN) != 0) overrideValues[slot] else authoredValues[slot]

	/**
	 * Sets the authored value for [slot], returning `true` if the normalized value changed.
	 * When [respectLock] is true and the slot is locked, returns `false` without mutating.
	 */
	public fun setAuthored(slot: Int, value: Float, respectLock: Boolean = false): Boolean {
		if (respectLock && isLocked(slot)) return false
		val normalized = normalizeValue(slot, value)
		val changed = authoredValues[slot] != normalized
		authoredValues[slot] = normalized
		if (!isOverridden(slot)) {
			updateOnKeyStopFlag(slot, normalized)
		}
		return changed
	}

	public fun setAuthored(parameterId: String, value: Float, respectLock: Boolean = false): Boolean {
		val slot = slots.slotOf(parameterId)
		if (slot < 0) return false
		return setAuthored(slot, value, respectLock)
	}

	/**
	 * Initializes [drivenValues] from [authoredValues] (or [overrideValues] when [FLAG_OVERRIDDEN] is set).
	 * Zero allocations; called at the start of every evaluation frame.
	 */
	public fun prepareDrivenFromAuthored() {
		for (slot in 0 until count) {
			drivenValues[slot] = if ((flags[slot] and FLAG_OVERRIDDEN) != 0) {
				overrideValues[slot]
			} else {
				authoredValues[slot]
			}
		}
	}

	/**
	 * Writes a normalized value into [drivenValues] for [slot], unless [FLAG_LOCKED] is set.
	 * Returns `true` if written.
	 */
	public fun writeDriven(slot: Int, value: Float): Boolean {
		if (slot !in 0 until count || (flags[slot] and FLAG_LOCKED) != 0) return false
		drivenValues[slot] = normalizeValue(slot, value)
		return true
	}

	public fun writeDriven(parameterId: String, value: Float): Boolean {
		val slot = slots.slotOf(parameterId)
		if (slot < 0) return false
		return writeDriven(slot, value)
	}

	/**
	 * Adds [delta] to `drivenValues[slot]` and normalizes, unless [FLAG_LOCKED] is set.
	 */
	public fun writeDrivenAdditive(slot: Int, delta: Float): Boolean {
		if (slot !in 0 until count || (flags[slot] and FLAG_LOCKED) != 0) return false
		drivenValues[slot] = normalizeValue(slot, drivenValues[slot] + delta)
		return true
	}

	/**
	 * Multiplies `drivenValues[slot]` by [factor] and normalizes, unless [FLAG_LOCKED] is set.
	 */
	public fun writeDrivenMultiplied(slot: Int, factor: Float): Boolean {
		if (slot !in 0 until count || (flags[slot] and FLAG_LOCKED) != 0) return false
		drivenValues[slot] = normalizeValue(slot, drivenValues[slot] * factor)
		return true
	}

	/**
	 * Resets [slot] authored value to its default and clears any override on it.
	 */
	public fun resetSlotToDefault(slot: Int) {
		flags[slot] = flags[slot] and FLAG_OVERRIDDEN.inv()
		overrideValues[slot] = 0f
		val def = defaultValues[slot]
		authoredValues[slot] = def
		drivenValues[slot] = def
		updateOnKeyStopFlag(slot, def)
	}

	/** Resets all authored and driven values to defaults and clears all transient overrides. */
	public fun resetToDefaults() {
		for (slot in 0 until count) {
			resetSlotToDefault(slot)
		}
	}

	/** Recomputes [FLAG_ON_KEY_STOP] across all slots against [authoredValues]/[overrideValues] or [drivenValues]. */
	public fun syncOnKeyStopFlags(useDriven: Boolean = false, tolerance: Float = DEFAULT_KEY_STOP_EPS) {
		for (slot in 0 until count) {
			val v = if (useDriven) drivenValues[slot] else effectiveBaseValue(slot)
			updateOnKeyStopFlag(slot, v, tolerance)
		}
	}

	private fun updateOnKeyStopFlag(slot: Int, value: Float, tolerance: Float = DEFAULT_KEY_STOP_EPS) {
		val stops = slots.rawKeyStops(slot)
		val onStop = stops != null && isNearAnyStop(stops, value, tolerance)
		setFlag(slot, FLAG_ON_KEY_STOP, onStop)
	}

	/** Cold-path batch sync of authored values by parameter ID. */
	public fun applyAuthoredMap(values: Map<String, Float>, resetUnspecifiedToDefault: Boolean = false) {
		if (resetUnspecifiedToDefault) {
			for (slot in 0 until count) {
				authoredValues[slot] = defaultValues[slot]
			}
		}
		for ((id, value) in values) {
			val slot = slots.slotOf(id)
			if (slot >= 0) {
				authoredValues[slot] = normalizeValue(slot, value)
			}
		}
		syncOnKeyStopFlags()
	}

	/** Cold-path helper returning a snapshot map of [drivenValues] keyed by parameter ID. */
	public fun toDrivenMap(): Map<String, Float> {
		val out = LinkedHashMap<String, Float>(count)
		for (slot in 0 until count) {
			out[slots.idOf(slot)] = drivenValues[slot]
		}
		return out
	}

	/** Cold-path helper returning a snapshot map of [authoredValues] keyed by parameter ID. */
	public fun toAuthoredMap(): Map<String, Float> {
		val out = LinkedHashMap<String, Float>(count)
		for (slot in 0 until count) {
			out[slots.idOf(slot)] = authoredValues[slot]
		}
		return out
	}

	public companion object {
		public const val FLAG_NONE: Int = 0
		public const val FLAG_LOCKED: Int = 1 shl 0
		public const val FLAG_KEYED_AT_CURRENT: Int = 1 shl 1
		public const val FLAG_ON_KEY_STOP: Int = 1 shl 2
		public const val FLAG_HAS_BINDINGS: Int = 1 shl 3
		public const val FLAG_OVERRIDDEN: Int = 1 shl 4
		public const val FLAG_REPEAT: Int = 1 shl 5
		public const val FLAG_HIDDEN: Int = 1 shl 6

		public const val DEFAULT_KEY_STOP_EPS: Float = 0.001f

		public fun fromRig(ir: RigIR): LiveParameterBus = LiveParameterBus(ParameterSlotTable.fromRig(ir))

		public fun fromTable(table: ParameterSlotTable): LiveParameterBus = LiveParameterBus(table)

		private fun isNearAnyStop(stops: FloatArray, value: Float, tolerance: Float): Boolean {
			for (i in stops.indices) {
				if (abs(stops[i] - value) < tolerance) return true
			}
			return false
		}
	}
}
