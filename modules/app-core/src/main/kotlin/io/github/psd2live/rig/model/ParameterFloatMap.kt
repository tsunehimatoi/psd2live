/** Compact, immutable, primitive-backed Map from ParameterId to Float for zero-boxing hot paths. */
package io.github.psd2live.rig.model

import java.util.Arrays

/**
 * Compact, immutable, primitive-backed [Map] from [ParameterId] to [Float].
 *
 * Eliminates per-frame `HashMap$Node[]`, `HashMap$Node`, and boxed `Float` heap churn on
 * 500+ parameter rigs during lockstep high-FPS preview, physics, and parameter-panel updates.
 * Hot-path consumers can read [getFloatOrNaN] / [keyArray] / [valuesArray] with zero boxing
 * while standard [Map] callers work transparently.
 */
class ParameterFloatMap(
	val keyArray: Array<ParameterId>,
	val valuesArray: FloatArray,
	private val indexByRaw: Map<String, Int>,
) : AbstractMap<ParameterId, Float>() {
	override val size: Int get() = keyArray.size

	fun getFloatOrNaN(key: ParameterId): Float {
		val idx = indexByRaw[key.raw] ?: return Float.NaN
		return valuesArray[idx]
	}

	fun indexOfRaw(raw: String): Int = indexByRaw[raw] ?: -1

	fun coversAll(other: Map<ParameterId, Float>): Boolean {
		if (other.isEmpty()) return true
		if (other is ParameterFloatMap) {
			if (other.keyArray === keyArray) return true
			val keys = other.keyArray
			for (i in keys.indices) {
				if (keys[i].raw !in indexByRaw) return false
			}
			return true
		}
		if (size < other.size) return false
		for (k in other.keys) {
			if (k.raw !in indexByRaw) return false
		}
		return true
	}

	override fun containsKey(key: ParameterId): Boolean = key.raw in indexByRaw

	override fun get(key: ParameterId): Float? {
		val idx = indexByRaw[key.raw] ?: return null
		return valuesArray[idx]
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other is ParameterFloatMap && keyArray === other.keyArray) {
			return Arrays.equals(valuesArray, other.valuesArray)
		}
		return super.equals(other)
	}

	override val entries: Set<Map.Entry<ParameterId, Float>>
		get() = object : AbstractSet<Map.Entry<ParameterId, Float>>() {
			override val size: Int get() = keyArray.size
			override fun iterator(): Iterator<Map.Entry<ParameterId, Float>> = object : Iterator<Map.Entry<ParameterId, Float>> {
				private var i = 0
				override fun hasNext(): Boolean = i < keyArray.size
				override fun next(): Map.Entry<ParameterId, Float> {
					val idx = i++
					return java.util.AbstractMap.SimpleImmutableEntry(keyArray[idx], valuesArray[idx])
				}
			}
		}

	companion object {
		/**
		 * Zero-HashMap merge of [overlay] onto [base] with range clamping against [parameters].
		 * Allocates only one dense `FloatArray(base.size)` when all [overlay] keys exist in [base]
		 * and [base] shares [parameters]' slot order (the 99.9% live preview/physics path).
		 */
		fun mergeClamped(
			base: ParameterFloatMap,
			overlay: ParameterFloatMap,
			parameters: List<Parameter>,
		): ParameterFloatMap? {
			if (base.size != parameters.size) return null
			val merged = base.valuesArray.copyOf()
			val ovKeys = overlay.keyArray
			val ovVals = overlay.valuesArray
			for (i in ovKeys.indices) {
				val slot = base.indexOfRaw(ovKeys[i].raw)
				if (slot < 0) return null
				val v = ovVals[i]
				val p = parameters[slot]
				merged[slot] = if (v.isFinite()) v.coerceIn(p.min, p.max) else p.default
			}
			return ParameterFloatMap(base.keyArray, merged, base.indexByRaw)
		}

		/**
		 * Zero-HashMap merge of [overlay] onto [base] using pre-resolved [overlayToBaseSlots].
		 * Returns `null` if any slot is negative or sizes mismatch so the caller can fall back cleanly.
		 */
		fun mergeClampedWithSlots(
			base: ParameterFloatMap,
			overlay: ParameterFloatMap,
			overlayToBaseSlots: IntArray,
			parameters: List<Parameter>,
		): ParameterFloatMap? {
			if (base.size != parameters.size || overlayToBaseSlots.size != overlay.size) return null
			val merged = base.valuesArray.copyOf()
			val ovVals = overlay.valuesArray
			for (i in overlayToBaseSlots.indices) {
				val slot = overlayToBaseSlots[i]
				if (slot < 0) return null
				val v = ovVals[i]
				val p = parameters[slot]
				merged[slot] = if (v.isFinite()) v.coerceIn(p.min, p.max) else p.default
			}
			return ParameterFloatMap(base.keyArray, merged, base.indexByRaw)
		}
	}
}
