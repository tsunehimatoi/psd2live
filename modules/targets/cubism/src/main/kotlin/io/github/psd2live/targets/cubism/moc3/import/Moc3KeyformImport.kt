/** Converts MOC3 keyform bindings into RigIR key grids and resolves default keyform cell indices. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.targets.cubism.moc3.format.model.KeyformBinding
import kotlin.math.abs

internal fun <TForm : Any> gridOf(
	context: Moc3ImportContext,
	binding: KeyformBinding?,
	formAt: (gridIndex: Int) -> TForm?,
): KeyGrid<TForm>? {
	if (binding == null) {
		return null
	}
	val axes =
		binding.axes.map { axis ->
			KeyAxis(
				parameter = context.parameterIds.getOrElse(axis.parameterIndex) { "" },
				keys = Floats.wrap(axis.keyPositions.copyOf()),
			)
		}
	val cells =
		(0 until binding.gridSize).mapNotNull { gridIndex ->
			formAt(gridIndex)?.let { form -> KeyCell(Ints.wrap(binding.keyIndices(gridIndex)), form) }
		}
	return KeyGrid(axes, cells)
}

internal fun defaultCellIndexOf(
	context: Moc3ImportContext,
	binding: KeyformBinding?,
): Int {
	if (binding == null) {
		return 0
	}
	var linearIndex = 0
	var stride = 1
	for (axis in binding.axes) {
		val defaultValue = context.defaultValueAt(axis.parameterIndex)
		var nearestKey = 0
		for (keyIndex in axis.keyPositions.indices) {
			if (abs(axis.keyPositions[keyIndex] - defaultValue) < abs(axis.keyPositions[nearestKey] - defaultValue)) {
				nearestKey = keyIndex
			}
		}
		linearIndex += nearestKey * stride
		stride *= axis.keyCount
	}
	return linearIndex
}
