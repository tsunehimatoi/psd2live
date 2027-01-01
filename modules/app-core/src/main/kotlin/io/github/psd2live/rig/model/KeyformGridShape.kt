/** Density checks, axis lookup, and axis-collapse helpers for keyform grids and channel grids. */
package io.github.psd2live.rig.model

import kotlin.math.abs

val KeyformGrid<*>.cellCount: Int
	get() = axes.fold(1) { count, axis -> count * axis.keys.size }

val KeyformGrid<*>.isDense: Boolean
	get() {
		val expectedCellCount = cellCount
		if (expectedCellCount <= 0 || cells.size != expectedCellCount) {
			return false
		}
		val seenIndices = HashSet<Int>(cells.size)
		for (cell in cells) {
			if (cell.coordinate.size != axes.size) {
				return false
			}
			val linearIndex = linearIndexOf(cell.coordinate)
			if (linearIndex < 0 || linearIndex >= expectedCellCount || !seenIndices.add(linearIndex)) {
				return false
			}
		}
		return true
	}

fun KeyformGrid<*>.axisIndexOf(parameterId: ParameterId): Int = axes.indexOfFirst { axis -> axis.parameterId == parameterId }

fun <TForm> KeyformGrid<TForm>.withAxisCollapsed(parameterId: ParameterId, keepKeyValue: Float): KeyformGrid<TForm>? =
	collapseAxis(parameterId, keepKeyValue, interpolator = null, retainConstant = false)

fun <TForm> KeyformGrid<TForm>.withAxisCollapsedRetainingConstant(
	parameterId: ParameterId,
	keepKeyValue: Float,
	interpolator: FormInterpolator<TForm>? = null,
): KeyformGrid<TForm> = collapseAxis(parameterId, keepKeyValue, interpolator, retainConstant = true) ?: this

fun KeyformGrid<MeshDeltaForm>.nullIfZeroConstant(): KeyformGrid<MeshDeltaForm>? {
	if (axes.isNotEmpty()) {
		return this
	}
	val deltas = cells.singleOrNull()?.form?.positionDeltas ?: return null
	return if (deltas.all { abs(it) <= 1e-6f }) null else this
}

private fun <TForm> KeyformGrid<TForm>.collapseAxis(
	parameterId: ParameterId,
	keepKeyValue: Float,
	interpolator: FormInterpolator<TForm>?,
	retainConstant: Boolean,
): KeyformGrid<TForm>? {
	val axisIndex = axisIndexOf(parameterId)
	if (axisIndex < 0) {
		return this
	}
	val keys = axes[axisIndex].keys
	if (keys.isEmpty()) {
		return if (retainConstant) this else null
	}
	val newAxes = axes.filterIndexed { index, _ -> index != axisIndex }
	if (newAxes.isEmpty() && !retainConstant) {
		return null
	}
	fun sliceAt(keepIndex: Int): KeyformGrid<TForm> {
		val newCells =
			cells
				.filter { cell -> cell.coordinate[axisIndex] == keepIndex }
				.map { cell -> KeyformCell(cell.coordinate.withElementRemoved(axisIndex), cell.form) }
		if (retainConstant && newCells.isEmpty()) {
			val fallback = cells.firstOrNull() ?: return this
			return KeyformGrid(newAxes, listOf(KeyformCell(IntArray(newAxes.size), fallback.form)))
		}
		return KeyformGrid(newAxes, newCells)
	}
	val exactOrClamped =
		interpolator == null ||
			!isDense ||
			keys.size < 2 ||
			!keepKeyValue.isFinite() ||
			keyIndexAt(parameterId, keepKeyValue) >= 0 ||
			keepKeyValue <= keys.first() + EPS_KEY ||
			keepKeyValue >= keys.last() - EPS_KEY
	if (exactOrClamped) {
		return sliceAt(nearestKeyIndex(keys, keepKeyValue))
	}
	val bracket = bindBracket(keys, keepKeyValue)
	if (bracket == null || bracket.fraction <= 0f) {
		return sliceAt(bracket?.index ?: nearestKeyIndex(keys, keepKeyValue))
	}
	val byIndex = cellsByLinearIndex
	val newCells = ArrayList<KeyformCell<TForm>>(cells.size / keys.size)
	for (cell in cells) {
		if (cell.coordinate[axisIndex] != bracket.index) {
			continue
		}
		val upperCoord = cell.coordinate.copyOf().also { it[axisIndex] = bracket.index + 1 }
		val upperForm = byIndex[linearIndexOf(upperCoord)]?.form
		val blended = if (upperForm != null) interpolator.interpolate(cell.form, upperForm, bracket.fraction) else cell.form
		newCells.add(KeyformCell(cell.coordinate.withElementRemoved(axisIndex), blended))
	}
	return KeyformGrid(newAxes, newCells)
}

fun KeyformGrid<*>.keyIndexAt(parameterId: ParameterId, value: Float): Int {
	val axisIndex = axisIndexOf(parameterId)
	if (axisIndex < 0) {
		return -1
	}
	return axes[axisIndex].keys.indexOfFirst { key -> abs(key - value) < EPS_KEY }
}

class CollapsedChannels(
	val channelGrids: ChannelGrids,
	val lifted: Map<FormChannel, ChannelValue>,
)

fun ChannelGrids.withAxisCollapsedLifting(
	parameterId: ParameterId,
	keepKeyValue: Float,
	channelFilter: (FormChannel) -> Boolean = { true },
): CollapsedChannels {
	var changed = false
	val scrubbed = LinkedHashMap<FormChannel, KeyformGrid<ChannelValue>>(gridsByChannel.size)
	val lifted = LinkedHashMap<FormChannel, ChannelValue>()
	for ((channel, grid) in gridsByChannel) {
		if (!channelFilter(channel) || grid.axisIndexOf(parameterId) < 0) {
			scrubbed[channel] = grid
			continue
		}
		val collapsed = grid.withAxisCollapsedRetainingConstant(parameterId, keepKeyValue, ChannelValueInterpolator)
		if (collapsed === grid) {
			scrubbed[channel] = grid
			continue
		}
		changed = true
		if (collapsed.axes.isNotEmpty()) {
			scrubbed[channel] = collapsed
		} else {
			collapsed.cells.firstOrNull()?.form?.let { lifted[channel] = it }
		}
	}
	return if (changed) CollapsedChannels(ChannelGrids(scrubbed), lifted) else CollapsedChannels(this, emptyMap())
}

private fun nearestKeyIndex(keys: FloatArray, value: Float): Int {
	if (keys.isEmpty()) {
		return 0
	}
	var bestIndex = 0
	var bestDistance = abs(keys[0] - value)
	for (keyIndex in 1 until keys.size) {
		val distance = abs(keys[keyIndex] - value)
		if (distance < bestDistance) {
			bestDistance = distance
			bestIndex = keyIndex
		}
	}
	return bestIndex
}

private fun IntArray.withElementRemoved(removeIndex: Int): IntArray {
	val result = IntArray(size - 1)
	var writeIndex = 0
	for (readIndex in indices) {
		if (readIndex != removeIndex) {
			result[writeIndex] = this[readIndex]
			writeIndex++
		}
	}
	return result
}
