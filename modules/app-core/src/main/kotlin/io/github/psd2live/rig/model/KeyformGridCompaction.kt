/** Lossless compaction of constant axes and redundant interior keys in dense keyform grids. */
package io.github.psd2live.rig.model

import io.github.psd2live.format.eval.compactDenseGridKeys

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
	val forms = arrayOfNulls<Any?>(cells.size)
	for (cell in cells) {
		forms[linearIndexOf(cell.coordinate)] = cell.form
	}
	val kept = compactDenseGridKeys(
		keys = axes.map { axis -> axis.keys },
		strides = strides(),
		forms = forms,
		interpolate = interpolator::interpolate,
		isExactlyEqual = interpolator::isExactlyEqual,
		epsKey = EPS_KEY,
		epsSpan = EPS_SPAN,
	) ?: return this
	return withOnlyKeptKeys(kept)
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
