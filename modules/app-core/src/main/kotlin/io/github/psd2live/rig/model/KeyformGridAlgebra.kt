/** Immutable editing algebra for seeding, inserting, moving, removing, and refining keyform grid keys. */
package io.github.psd2live.rig.model

import kotlin.math.abs

enum class OutOfSpanKeyPolicy {
	Extend,
	Reject,
}

fun <TForm> KeyformGrid<TForm>?.withAxisSeeded(parameter: Parameter, currentForm: TForm): KeyformGrid<TForm>? {
	if (this != null && axisIndexOf(parameter.id) >= 0) {
		return this
	}
	if (this != null && !isDense) {
		return null
	}
	val seedKeys = distinctSortedKeys(floatArrayOf(parameter.min, parameter.default, parameter.max))
	if (seedKeys.size < 2) {
		return null
	}
	val newAxis = KeyformAxis(parameter.id, seedKeys)
	if (this == null) {
		val cells = seedKeys.indices.map { keyIndex -> KeyformCell(intArrayOf(keyIndex), currentForm) }
		return KeyformGrid(listOf(newAxis), cells)
	}
	val replicated =
		buildList {
			for (keyIndex in seedKeys.indices) {
				for (cell in cells) {
					add(KeyformCell(cell.coordinate + keyIndex, cell.form))
				}
			}
		}
	return KeyformGrid(axes + newAxis, replicated)
}

fun <TForm> KeyformGrid<TForm>.withKeyInserted(
	parameterId: ParameterId,
	keyValue: Float,
	interpolator: FormInterpolator<TForm>,
	outOfSpan: OutOfSpanKeyPolicy = OutOfSpanKeyPolicy.Extend,
): KeyformGrid<TForm> {
	val axisIndex = axisIndexOf(parameterId)
	if (axisIndex < 0 || !isDense) {
		return this
	}
	val oldKeys = axes[axisIndex].keys
	if (oldKeys.isEmpty()) {
		return this
	}
	if (keyIndexAt(parameterId, keyValue) >= 0) {
		return this
	}
	val insertPosition = oldKeys.count { existing -> existing < keyValue }
	val isBelowSpan = insertPosition == 0
	val isAboveSpan = insertPosition == oldKeys.size
	if ((isBelowSpan || isAboveSpan) && outOfSpan == OutOfSpanKeyPolicy.Reject) {
		return this
	}
	if (!spansStayResolvable(oldKeys, keyValue, insertPosition)) {
		return this
	}
	val newKeys = FloatArray(oldKeys.size + 1)
	oldKeys.copyInto(newKeys, destinationOffset = 0, startIndex = 0, endIndex = insertPosition)
	newKeys[insertPosition] = keyValue
	oldKeys.copyInto(newKeys, destinationOffset = insertPosition + 1, startIndex = insertPosition, endIndex = oldKeys.size)

	val formByOldIndex = cells.associate { cell -> linearIndexOf(cell.coordinate) to cell.form }
	val newAxes = axes.toMutableList()
	newAxes[axisIndex] = KeyformAxis(parameterId, newKeys)

	val lowerSourceKeyIndex = if (isBelowSpan) 0 else insertPosition - 1
	val upperSourceKeyIndex = if (isAboveSpan) oldKeys.size - 1 else insertPosition
	val blendFraction =
		if (isBelowSpan || isAboveSpan) {
			0f
		} else {
			val span = oldKeys[upperSourceKeyIndex] - oldKeys[lowerSourceKeyIndex]
			if (span >= EPS_SPAN) (keyValue - oldKeys[lowerSourceKeyIndex]) / span else 0f
		}

	val newCells = ArrayList<KeyformCell<TForm>>(cells.size + cells.size / maxOf(1, oldKeys.size) + 1)
	for (cell in cells) {
		val shifted = cell.coordinate.copyOf()
		if (shifted[axisIndex] >= insertPosition) {
			shifted[axisIndex] = shifted[axisIndex] + 1
		}
		newCells.add(KeyformCell(shifted, cell.form))
	}
	for (cell in cells) {
		if (cell.coordinate[axisIndex] != 0) {
			continue
		}
		val lowerCoordinate = cell.coordinate.copyOf().also { it[axisIndex] = lowerSourceKeyIndex }
		val upperCoordinate = cell.coordinate.copyOf().also { it[axisIndex] = upperSourceKeyIndex }
		val lowerForm = formByOldIndex[linearIndexOf(lowerCoordinate)] ?: continue
		val upperForm = formByOldIndex[linearIndexOf(upperCoordinate)] ?: continue
		val insertedForm =
			if (lowerSourceKeyIndex == upperSourceKeyIndex) {
				lowerForm
			} else {
				interpolator.interpolate(lowerForm, upperForm, blendFraction)
			}
		val insertedCoordinate = cell.coordinate.copyOf().also { it[axisIndex] = insertPosition }
		newCells.add(KeyformCell(insertedCoordinate, insertedForm))
	}
	return KeyformGrid(newAxes.toList(), newCells)
}

fun KeyformGrid<*>.keyDestinationFor(parameterId: ParameterId, keyIndex: Int, newValue: Float): Float? {
	val axisIndex = axisIndexOf(parameterId)
	if (axisIndex < 0 || !isDense) {
		return null
	}
	val keys = axes[axisIndex].keys
	if (keyIndex < 0 || keyIndex >= keys.size) {
		return null
	}
	var nearestIndex = -1
	var nearestDistance = Float.MAX_VALUE
	for (index in keys.indices) {
		if (index == keyIndex) {
			continue
		}
		val distance = abs(keys[index] - newValue)
		if (distance < nearestDistance) {
			nearestDistance = distance
			nearestIndex = index
		}
	}
	if (nearestDistance >= EPS_SPAN || nearestIndex < 0) {
		return newValue
	}
	val nearestOther = keys[nearestIndex]
	val approachingFromBelow =
		if (newValue == nearestOther) {
			nearestOther >= axisMidpointExcluding(keys, keyIndex)
		} else {
			newValue < nearestOther
		}
	val nudged = if (approachingFromBelow) nearestOther - EPS_SPAN else nearestOther + EPS_SPAN
	return if (collidesBeyond(keys, keyIndex, nearestIndex, nudged)) null else nudged
}

private fun collidesBeyond(keys: FloatArray, keyIndex: Int, nudgedOffIndex: Int, value: Float): Boolean {
	for (index in keys.indices) {
		if (index != keyIndex && index != nudgedOffIndex && abs(keys[index] - value) < EPS_SPAN) {
			return true
		}
	}
	return false
}

private fun axisMidpointExcluding(keys: FloatArray, keyIndex: Int): Float {
	var lowest = Float.MAX_VALUE
	var highest = -Float.MAX_VALUE
	for (index in keys.indices) {
		if (index == keyIndex) {
			continue
		}
		lowest = minOf(lowest, keys[index])
		highest = maxOf(highest, keys[index])
	}
	return if (lowest > highest) keys[keyIndex] else (lowest + highest) / 2f
}

fun KeyformGrid<*>.keyIndexAfterInsert(parameterId: ParameterId, keyValue: Float): Int {
	val axisIndex = axisIndexOf(parameterId)
	if (axisIndex < 0 || !isDense) {
		return -1
	}
	val keys = axes[axisIndex].keys
	if (keys.isEmpty() || keyIndexAt(parameterId, keyValue) >= 0) {
		return -1
	}
	return keys.count { existing -> existing < keyValue }
}

fun KeyformGrid<*>.keyIndexAfterMove(parameterId: ParameterId, keyIndex: Int, newValue: Float): Int {
	val axisIndex = axisIndexOf(parameterId)
	val destination = keyDestinationFor(parameterId, keyIndex, newValue) ?: return keyIndex
	val keys = axes[axisIndex].keys
	var below = 0
	for (index in keys.indices) {
		if (index == keyIndex) {
			continue
		}
		if (keys[index] < destination || (keys[index] == destination && index < keyIndex)) {
			below++
		}
	}
	return below
}

fun <TForm> KeyformGrid<TForm>.withKeyMoved(parameterId: ParameterId, keyIndex: Int, newValue: Float): KeyformGrid<TForm> {
	val axisIndex = axisIndexOf(parameterId)
	val destination = keyDestinationFor(parameterId, keyIndex, newValue) ?: return this
	val keys = axes[axisIndex].keys
	if (destination == keys[keyIndex]) {
		return this
	}

	val movedValues = FloatArray(keys.size) { index -> if (index == keyIndex) destination else keys[index] }
	val oldOrdinalsInNewOrder = keys.indices.sortedBy { index -> movedValues[index] }
	val newKeys = FloatArray(keys.size) { newIndex -> movedValues[oldOrdinalsInNewOrder[newIndex]] }

	val newOrdinalByOld = IntArray(keys.size)
	for (newIndex in oldOrdinalsInNewOrder.indices) {
		newOrdinalByOld[oldOrdinalsInNewOrder[newIndex]] = newIndex
	}

	val newAxes = axes.toMutableList()
	newAxes[axisIndex] = KeyformAxis(parameterId, newKeys)
	val reordered = oldOrdinalsInNewOrder.withIndex().any { (newIndex, oldIndex) -> newIndex != oldIndex }
	if (!reordered) {
		return KeyformGrid(newAxes.toList(), cells)
	}
	val movedCells =
		cells.map { cell ->
			val coordinate = cell.coordinate.copyOf()
			coordinate[axisIndex] = newOrdinalByOld[coordinate[axisIndex]]
			KeyformCell(coordinate, cell.form)
		}
	return KeyformGrid(newAxes.toList(), movedCells)
}

fun <TForm> KeyformGrid<TForm>.withKeyRemoved(
	parameterId: ParameterId,
	keyIndex: Int,
	collapseBelowKeyCount: Int = 2,
	retainConstant: Boolean = false,
): KeyformGrid<TForm>? {
	val axisIndex = axisIndexOf(parameterId)
	if (axisIndex < 0 || !isDense) {
		return this
	}
	val oldKeys = axes[axisIndex].keys
	if (keyIndex < 0 || keyIndex >= oldKeys.size) {
		return this
	}
	if (oldKeys.size - 1 < collapseBelowKeyCount) {
		val survivingKeyIndex = if (keyIndex == 0) minOf(1, oldKeys.size - 1) else keyIndex - 1
		return if (retainConstant) {
			withAxisCollapsedRetainingConstant(parameterId, oldKeys[survivingKeyIndex])
		} else {
			withAxisCollapsed(parameterId, oldKeys[survivingKeyIndex])
		}
	}
	val newKeys = FloatArray(oldKeys.size - 1)
	oldKeys.copyInto(newKeys, destinationOffset = 0, startIndex = 0, endIndex = keyIndex)
	oldKeys.copyInto(newKeys, destinationOffset = keyIndex, startIndex = keyIndex + 1, endIndex = oldKeys.size)
	val newAxes = axes.toMutableList()
	newAxes[axisIndex] = KeyformAxis(parameterId, newKeys)
	val newCells =
		cells.mapNotNull { cell ->
			val keyOnAxis = cell.coordinate[axisIndex]
			when {
				keyOnAxis == keyIndex -> null
				keyOnAxis > keyIndex -> KeyformCell(cell.coordinate.copyOf().also { it[axisIndex] = keyOnAxis - 1 }, cell.form)
				else -> cell
			}
		}
	return KeyformGrid(newAxes.toList(), newCells)
}

fun <TForm> KeyformGrid<TForm>.withCellWritten(coordinate: IntArray, form: TForm): KeyformGrid<TForm> {
	if (coordinate.size != axes.size) {
		return this
	}
	val targetIndex = linearIndexOf(coordinate)
	var replaced = false
	val newCells =
		cells.map { cell ->
			if (!replaced && linearIndexOf(cell.coordinate) == targetIndex) {
				replaced = true
				KeyformCell(coordinate.copyOf(), form)
			} else {
				cell
			}
		}
	return if (replaced) {
		KeyformGrid(axes, newCells)
	} else {
		KeyformGrid(axes, newCells + KeyformCell(coordinate.copyOf(), form))
	}
}

fun <TForm> KeyformGrid<TForm>.withFormCaptured(
	pose: (ParameterId) -> Float,
	form: TForm,
	interpolator: FormInterpolator<TForm>,
): KeyformGrid<TForm> {
	if (!isDense || axes.isEmpty()) {
		return this
	}
	var working = this
	for (axis in axes) {
		val poseValue = pose(axis.parameterId)
		if (working.keyIndexAt(axis.parameterId, poseValue) >= 0) {
			continue
		}
		working = working.withKeyInserted(axis.parameterId, poseValue, interpolator)
	}
	val coordinate = IntArray(working.axes.size)
	for (axisIndex in working.axes.indices) {
		val axis = working.axes[axisIndex]
		val poseValue = pose(axis.parameterId)
		val keyIndex = working.keyIndexAt(axis.parameterId, poseValue)
		if (keyIndex < 0) {
			return this
		}
		coordinate[axisIndex] = keyIndex
	}
	return working.withCellWritten(coordinate, form)
}

fun <TForm> KeyformGrid<TForm>.refinedToUnion(
	unionKeysByParameter: Map<ParameterId, FloatArray>,
	parameterRanges: Map<ParameterId, ClosedFloatingPointRange<Float>>,
	interpolator: FormInterpolator<TForm>,
): KeyformGrid<TForm> {
	if (!isDense) {
		return this
	}
	var working = this
	for ((parameterId, unionKeys) in unionKeysByParameter) {
		val axisIndex = working.axisIndexOf(parameterId)
		if (axisIndex >= 0) {
			val ownKeys = working.axes[axisIndex].keys
			if (ownKeys.isEmpty()) {
				continue
			}
			val spanStart = ownKeys.first()
			val spanEnd = ownKeys.last()
			for (unionKey in unionKeys.sortedArray()) {
				if (unionKey > spanStart && unionKey < spanEnd) {
					working = working.withKeyInserted(parameterId, unionKey, interpolator, OutOfSpanKeyPolicy.Reject)
				}
			}
		} else {
			val range = parameterRanges[parameterId] ?: continue
			val appendedKeys = distinctSortedKeys(unionKeys + range.start + range.endInclusive)
			if (appendedKeys.size < 2) {
				continue
			}
			val newAxis = KeyformAxis(parameterId, appendedKeys)
			val replicated =
				buildList {
					for (keyIndex in appendedKeys.indices) {
						for (cell in working.cells) {
							add(KeyformCell(cell.coordinate + keyIndex, cell.form))
						}
					}
				}
			working = KeyformGrid(working.axes + newAxis, replicated)
		}
	}
	return working
}

private fun distinctSortedKeys(candidates: FloatArray): FloatArray {
	val sorted = candidates.sortedArray()
	val kept = ArrayList<Float>(sorted.size)
	for (candidate in sorted) {
		if (kept.isEmpty() || abs(kept.last() - candidate) >= EPS_KEY) {
			kept.add(candidate)
		}
	}
	return kept.toFloatArray()
}

private fun spansStayResolvable(existingKeys: FloatArray, keyValue: Float, insertPosition: Int): Boolean {
	if (insertPosition > 0 && keyValue - existingKeys[insertPosition - 1] < EPS_SPAN) {
		return false
	}
	if (insertPosition < existingKeys.size && existingKeys[insertPosition] - keyValue < EPS_SPAN) {
		return false
	}
	return true
}
