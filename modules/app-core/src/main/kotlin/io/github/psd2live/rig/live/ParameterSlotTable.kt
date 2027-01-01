/**
 * Contiguous integer slot index table compiled from RigIR parameters and parameter roles.
 */
package io.github.psd2live.rig.live

import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterRole
import io.github.psd2live.format.model.RigIR

/** Sentinel returned by [ParameterSlotTable.slotOf] when a parameter ID is absent. */
public const val INVALID_SLOT: Int = -1

/**
 * Contiguous `0 until count` integer slot index compiled from [RigIR.parameters].
 *
 * Built once when a rig loads or its parameter list changes; hot-path systems index directly into
 * [LiveParameterBus] arrays by slot without touching maps or string keys.
 */
public class ParameterSlotTable private constructor(
	private val ids: Array<String>,
	private val names: Array<String>,
	private val mins: FloatArray,
	private val maxs: FloatArray,
	private val defaults: FloatArray,
	private val blendFlags: BooleanArray,
	private val repeatFlags: BooleanArray,
	private val keyStops: Array<FloatArray?>,
	private val indexById: Map<String, Int>,
	private val roleSlotsMap: Map<String, IntArray>,
) {
	/** Total number of parameter slots (`0 until count`). */
	public val count: Int get() = ids.size

	/** Role names declared in the rig (for example `EyeBlink`, `LipSync`). */
	public val roleNames: Set<String> get() = roleSlotsMap.keys

	/** Returns the contiguous slot in `0 until count`, or [INVALID_SLOT] if [parameterId] is unknown. */
	public fun slotOf(parameterId: String): Int = indexById[parameterId] ?: INVALID_SLOT

	public operator fun contains(parameterId: String): Boolean = parameterId in indexById

	/** Returns the slot for [parameterId] or throws [IllegalArgumentException] when absent. */
	public fun indexOrThrow(parameterId: String): Int =
		indexById[parameterId] ?: throw IllegalArgumentException("Unknown parameter: $parameterId")

	public fun idOf(slot: Int): String = ids[slot]

	public fun nameOf(slot: Int): String = names[slot]

	public fun minOf(slot: Int): Float = mins[slot]

	public fun maxOf(slot: Int): Float = maxs[slot]

	public fun defaultOf(slot: Int): Float = defaults[slot]

	public fun isBlend(slot: Int): Boolean = blendFlags[slot]

	public fun isRepeat(slot: Int): Boolean = repeatFlags[slot]

	public fun keyStopsOf(slot: Int): FloatArray? = keyStops[slot]?.copyOf()

	fun rawKeyStops(slot: Int): FloatArray? = keyStops[slot]

	/** Returns a copy of the parameter slots assigned to [role], or an empty array when absent. */
	public fun slotsForRole(role: String): IntArray = roleSlotsMap[role]?.copyOf() ?: IntArray(0)

	fun rawSlotsForRole(role: String): IntArray = roleSlotsMap[role] ?: EMPTY_INT_ARRAY

	/** Returns an ordered list of parameter IDs indexed by slot. */
	public fun parameterIds(): List<String> = ids.toList()

	fun initBusArrays(
		minOut: FloatArray,
		maxOut: FloatArray,
		defaultOut: FloatArray,
		authoredOut: FloatArray,
		drivenOut: FloatArray,
		flagsOut: IntArray,
	) {
		val n = count
		mins.copyInto(minOut, 0, 0, n)
		maxs.copyInto(maxOut, 0, 0, n)
		defaults.copyInto(defaultOut, 0, 0, n)
		defaults.copyInto(authoredOut, 0, 0, n)
		defaults.copyInto(drivenOut, 0, 0, n)
		for (i in 0 until n) {
			flagsOut[i] = if (repeatFlags[i]) LiveParameterBus.FLAG_REPEAT else LiveParameterBus.FLAG_NONE
		}
	}

	public companion object {
		private val EMPTY_INT_ARRAY = IntArray(0)

		public val Empty: ParameterSlotTable = fromParameters(emptyList())

		public fun fromRig(ir: RigIR): ParameterSlotTable = fromParameters(ir.parameters, ir.parameterRoles)

		public fun fromParameters(
			parameters: List<Parameter>,
			parameterRoles: List<ParameterRole> = emptyList(),
		): ParameterSlotTable {
			val n = parameters.size
			val ids = Array(n) { "" }
			val names = Array(n) { "" }
			val mins = FloatArray(n)
			val maxs = FloatArray(n)
			val defaults = FloatArray(n)
			val blendFlags = BooleanArray(n)
			val repeatFlags = BooleanArray(n)
			val keyStops = Array<FloatArray?>(n) { null }
			val indexById = HashMap<String, Int>(n * 2)

			for (i in 0 until n) {
				val p = parameters[i]
				require(indexById.put(p.id, i) == null) { "Duplicate parameter ID: ${p.id}" }
				ids[i] = p.id
				names[i] = p.name
				val lo = minOf(p.min, p.max)
				val hi = maxOf(p.min, p.max)
				mins[i] = lo
				maxs[i] = hi
				defaults[i] = p.default.coerceIn(lo, hi)
				blendFlags[i] = p.blend
				repeatFlags[i] = p.repeat
				val stops = p.keys?.shared()
				if (stops != null && stops.isNotEmpty()) {
					keyStops[i] = stops.copyOf().also { it.sort() }
				}
			}

			val roleMap = LinkedHashMap<String, IntArray>(parameterRoles.size)
			for (role in parameterRoles) {
				val slots = ArrayList<Int>(role.parameters.size)
				for (paramId in role.parameters) {
					val slot = indexById[paramId]
					if (slot != null) slots.add(slot)
				}
				roleMap[role.role] = slots.toIntArray()
			}

			return ParameterSlotTable(
				ids = ids,
				names = names,
				mins = mins,
				maxs = maxs,
				defaults = defaults,
				blendFlags = blendFlags,
				repeatFlags = repeatFlags,
				keyStops = keyStops,
				indexById = indexById,
				roleSlotsMap = roleMap,
			)
		}
	}
}
