/** Lossless compaction of constant axes and redundant interior keys in dense keyform grids. */
package io.github.psd2live.rig.model

import kotlin.math.abs

sealed interface CompactionResult<TForm> {
	class Constant<TForm>(val form: TForm) : CompactionResult<TForm>
	class Reduced<TForm>(val grid: KeyformGrid<TForm>) : CompactionResult<TForm>
}

fun <TForm> KeyformGrid<TForm>.compacted(
	interpolator: FormInterpolator<TForm>,
	valueKind: ChannelValueKind? = null,
	axisSpansRange: (KeyformAxis) -> Boolean = { true },
): CompactionResult<TForm> {
	if (!isDense) {
		return CompactionResult.Reduced(this)
	}
	val allowsInteriorKeyDrop = valueKind != ChannelValueKind.FLAG
	var working = this
	var axisIndex = 0
	while (axisIndex < working.axes.size) {
		if (working.axes.size > 1 && axisSpansRange(working.axes[axisIndex]) && working.isConstantAlong(axisIndex, interpolator)) {
			working = working.withAxisDropped(axisIndex)
		} else {
			axisIndex++
		}
	}
	if (working.axes.size == 1 && axisSpansRange(working.axes[0]) && working.isConstantAlong(0, interpolator)) {
		val soleForm = working.cells.firstOrNull()?.form ?: return CompactionResult.Reduced(working)
		return CompactionResult.Constant(soleForm)
	}
	if (working.axes.isEmpty()) {
		val soleForm = working.cells.firstOrNull()?.form ?: return CompactionResult.Reduced(working)
		return CompactionResult.Constant(soleForm)
	}
	if (!allowsInteriorKeyDrop) {
		return CompactionResult.Reduced(working)
	}
	return CompactionResult.Reduced(working.withVerifiedInteriorKeyDrops(interpolator))
}

private fun <TForm> KeyformGrid<TForm>.withVerifiedInteriorKeyDrops(interpolator: FormInterpolator<TForm>): KeyformGrid<TForm> {
	if (axes.distinctBy { axis -> axis.parameterId }.size != axes.size || axes.any { axis -> !axis.keys.isStrictlyAscending() }) {
		return this
	}
	val dense = DenseKeyforms(this)
	val mustKeep = axes.map { axis -> BooleanArray(axis.keys.size) }
	while (true) {
		val kept = dense.greedyKeptKeys(interpolator, mustKeep)
		if (kept.all { mask -> mask.all { it } }) {
			return this
		}
		val restored = dense.restoredForms(kept, interpolator)
		when (dense.keepMismatchedKeys(restored, kept, mustKeep, interpolator)) {
			Verification.Restored -> return withOnlyKeptKeys(kept)
			Verification.Retry -> continue
			Verification.Stuck -> return this
		}
	}
}

private enum class Verification {
	Restored,
	Retry,
	Stuck,
}

private class DenseKeyforms<TForm>(grid: KeyformGrid<TForm>) {
	val keys: List<FloatArray> = grid.axes.map { axis -> axis.keys }
	val strides: IntArray = grid.strides()
	private val forms: Array<Any?> = arrayOfNulls(grid.cells.size)

	init {
		for (cell in grid.cells) {
			forms[grid.linearIndexOf(cell.coordinate)] = cell.form
		}
	}

	fun greedyKeptKeys(interpolator: FormInterpolator<TForm>, mustKeep: List<BooleanArray>): List<BooleanArray> {
		val kept = keys.map { axisKeys -> BooleanArray(axisKeys.size) { true } }
		for (axisIndex in keys.indices) {
			val axisKeys = keys[axisIndex]
			if (axisKeys.size < 3) {
				continue
			}
			val starts = lineStarts(axisIndex, List(keys.size) { otherAxis -> if (otherAxis < axisIndex) kept[otherAxis] else null })
			var lowerKeyIndex = 0
			for (keyIndex in 1 until axisKeys.size - 1) {
				if (!mustKeep[axisIndex][keyIndex] && isPlateau(axisIndex, starts, lowerKeyIndex, keyIndex, interpolator)) {
					kept[axisIndex][keyIndex] = false
				} else {
					lowerKeyIndex = keyIndex
				}
			}
		}
		return kept
	}

	fun restoredForms(kept: List<BooleanArray>, interpolator: FormInterpolator<TForm>): Array<Any?> {
		val restored = arrayOfNulls<Any?>(forms.size)
		forEachCell { linearIndex, coordinate ->
			if (coordinate.indices.all { axisIndex -> kept[axisIndex][coordinate[axisIndex]] }) {
				restored[linearIndex] = forms[linearIndex]
			}
		}
		val present = kept.map { mask -> mask.copyOf() }
		for (axisIndex in keys.indices) {
			val axisKeys = keys[axisIndex]
			val axisPresent = present[axisIndex]
			if (axisPresent.all { it }) {
				continue
			}
			val starts = lineStarts(axisIndex, present)
			val stride = strides[axisIndex]
			for (keyIndex in axisKeys.indices) {
				if (axisPresent[keyIndex]) {
					continue
				}
				val keyValue = axisKeys[keyIndex]
				val lowerKeyIndex = (keyIndex - 1 downTo 0).first { index -> axisPresent[index] }
				val upperKeyIndex = (keyIndex + 1 until axisKeys.size).first { index -> axisPresent[index] }
				val lowerKey = axisKeys[lowerKeyIndex]
				val upperKey = axisKeys[upperKeyIndex]
				if (abs(lowerKey - keyValue) < EPS_KEY || abs(upperKey - keyValue) < EPS_KEY) {
					continue
				}
				if (keyValue - lowerKey < EPS_SPAN || upperKey - keyValue < EPS_SPAN) {
					continue
				}
				val span = upperKey - lowerKey
				val fraction = if (span >= EPS_SPAN) (keyValue - lowerKey) / span else 0f
				for (start in starts) {
					val lowerForm = restored.formAt(start + lowerKeyIndex * stride) ?: continue
					val upperForm = restored.formAt(start + upperKeyIndex * stride) ?: continue
					restored[start + keyIndex * stride] = interpolator.interpolate(lowerForm, upperForm, fraction)
				}
				axisPresent[keyIndex] = true
			}
		}
		return restored
	}

	fun keepMismatchedKeys(
		restored: Array<Any?>,
		kept: List<BooleanArray>,
		mustKeep: List<BooleanArray>,
		interpolator: FormInterpolator<TForm>,
	): Verification {
		var mismatched = false
		var keptADroppedKey = false
		forEachCell { linearIndex, coordinate ->
			val restoredForm = restored.formAt(linearIndex)
			if (restoredForm == null || !interpolator.isExactlyEqual(restoredForm, forms.formAt(linearIndex)!!)) {
				mismatched = true
				for (axisIndex in coordinate.indices) {
					val keyIndex = coordinate[axisIndex]
					if (!mustKeep[axisIndex][keyIndex]) {
						mustKeep[axisIndex][keyIndex] = true
						keptADroppedKey = keptADroppedKey || !kept[axisIndex][keyIndex]
					}
				}
			}
		}
		return when {
			!mismatched -> Verification.Restored
			keptADroppedKey -> Verification.Retry
			else -> Verification.Stuck
		}
	}

	private fun isPlateau(
		axisIndex: Int,
		starts: IntArray,
		lowerKeyIndex: Int,
		keyIndex: Int,
		interpolator: FormInterpolator<TForm>,
	): Boolean {
		val axisKeys = keys[axisIndex]
		val upperKeyIndex = keyIndex + 1
		val span = axisKeys[upperKeyIndex] - axisKeys[lowerKeyIndex]
		if (span < EPS_SPAN) {
			return false
		}
		val fraction = (axisKeys[keyIndex] - axisKeys[lowerKeyIndex]) / span
		val stride = strides[axisIndex]
		for (start in starts) {
			val form = forms.formAt(start + keyIndex * stride)!!
			val lowerForm = forms.formAt(start + lowerKeyIndex * stride)!!
			val upperForm = forms.formAt(start + upperKeyIndex * stride)!!
			if (!interpolator.isExactlyEqual(lowerForm, form) ||
				!interpolator.isExactlyEqual(upperForm, form) ||
				!interpolator.isExactlyEqual(interpolator.interpolate(lowerForm, upperForm, fraction), form)
			) {
				return false
			}
		}
		return true
	}

	private fun lineStarts(axisIndex: Int, allowed: List<BooleanArray?>): IntArray {
		var starts = intArrayOf(0)
		for (otherAxis in keys.indices) {
			if (otherAxis == axisIndex) {
				continue
			}
			val mask = allowed[otherAxis]
			val keyIndices = keys[otherAxis].indices.filter { keyIndex -> mask == null || mask[keyIndex] }
			val next = IntArray(starts.size * keyIndices.size)
			var writeIndex = 0
			for (keyIndex in keyIndices) {
				val offset = keyIndex * strides[otherAxis]
				for (start in starts) {
					next[writeIndex++] = start + offset
				}
			}
			starts = next
		}
		return starts
	}

	private inline fun forEachCell(action: (Int, IntArray) -> Unit) {
		val coordinate = IntArray(keys.size)
		for (linearIndex in forms.indices) {
			action(linearIndex, coordinate)
			var axisIndex = 0
			while (axisIndex < coordinate.size) {
				coordinate[axisIndex]++
				if (coordinate[axisIndex] < keys[axisIndex].size) {
					break
				}
				coordinate[axisIndex] = 0
				axisIndex++
			}
		}
	}

	@Suppress("UNCHECKED_CAST")
	private fun Array<Any?>.formAt(linearIndex: Int): TForm? = this[linearIndex] as TForm?
}

private fun FloatArray.isStrictlyAscending(): Boolean = (0 until size - 1).all { index -> this[index] < this[index + 1] }

private fun <TForm> KeyformGrid<TForm>.withOnlyKeptKeys(kept: List<BooleanArray>): KeyformGrid<TForm> {
	val newKeyIndex =
		kept.map { mask ->
			var nextIndex = 0
			IntArray(mask.size) { keyIndex -> if (mask[keyIndex]) nextIndex++ else -1 }
		}
	val newAxes =
		axes.mapIndexed { axisIndex, axis ->
			KeyformAxis(axis.parameterId, axis.keys.filterIndexed { keyIndex, _ -> kept[axisIndex][keyIndex] }.toFloatArray())
		}
	val newCells =
		cells.mapNotNull { cell ->
			val coordinate = IntArray(cell.coordinate.size) { axisIndex -> newKeyIndex[axisIndex][cell.coordinate[axisIndex]] }
			when {
				coordinate.any { keyIndex -> keyIndex < 0 } -> null
				coordinate.contentEquals(cell.coordinate) -> cell
				else -> KeyformCell(coordinate, cell.form)
			}
		}
	return KeyformGrid(newAxes, newCells)
}

private fun <TForm> KeyformGrid<TForm>.isConstantAlong(axisIndex: Int, interpolator: FormInterpolator<TForm>): Boolean {
	val keyCount = axes[axisIndex].keys.size
	if (keyCount <= 1) {
		return true
	}
	val formByIndex = cells.associate { cell -> linearIndexOf(cell.coordinate) to cell.form }
	for (cell in cells) {
		if (cell.coordinate[axisIndex] == 0) {
			continue
		}
		val baseCoordinate = cell.coordinate.copyOf().also { it[axisIndex] = 0 }
		val baseForm = formByIndex[linearIndexOf(baseCoordinate)] ?: return false
		if (!interpolator.isExactlyEqual(baseForm, cell.form)) {
			return false
		}
	}
	return true
}

private fun <TForm> KeyformGrid<TForm>.withAxisDropped(axisIndex: Int): KeyformGrid<TForm> {
	val newAxes = axes.filterIndexed { index, _ -> index != axisIndex }
	val newCells =
		cells
			.filter { cell -> cell.coordinate[axisIndex] == 0 }
			.map { cell ->
				val reduced = IntArray(cell.coordinate.size - 1)
				var writeIndex = 0
				for (readIndex in cell.coordinate.indices) {
					if (readIndex != axisIndex) {
						reduced[writeIndex] = cell.coordinate[readIndex]
						writeIndex++
					}
				}
				KeyformCell(reduced, cell.form)
			}
	return KeyformGrid(newAxes, newCells)
}
